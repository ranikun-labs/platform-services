package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.adapter.persistence.entity.PasswordCredentialEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PasswordCredentialJpaRepository;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupRecord;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupRecord.State;
import com.ranikunlabs.platform.identity.application.port.signup.SharedSignupStore;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL adapter for {@code identity.shared_signup} (contract §3.11). The winner of a race is decided by
 * one conditional row UPDATE; there is no advisory lock, saga, or in-memory lock. Each public method commits in
 * its own transaction before it returns.
 *
 * <p>Account creation reuses the Carelog pattern: an INACTIVE account and its credential are created together,
 * and the only INACTIVE to ACTIVE write is {@link PlatformAccountEntity#activatePendingRegistration()}.
 */
public final class JdbcSharedSignupStore implements SharedSignupStore {

    private static final String SELECT_ROW = "select application_id, account_id, state, generation, ticket_hash, "
            + "ticket_expires_at, owner_hmac from identity.shared_signup where application_id = ?";

    private final PlatformAccountJpaRepository accounts;
    private final PasswordCredentialJpaRepository credentials;
    private final PasswordEncoder passwords;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public JdbcSharedSignupStore(PlatformAccountJpaRepository accounts, PasswordCredentialJpaRepository credentials,
                                 PasswordEncoder passwords, JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.accounts = Objects.requireNonNull(accounts);
        this.credentials = Objects.requireNonNull(credentials);
        this.passwords = Objects.requireNonNull(passwords);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transaction = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public boolean insertIfAbsent(SharedSignupRecord record) {
        if (record.state() != State.NOT_STARTED) {
            throw new IllegalArgumentException("A new reservation starts as NOT_STARTED");
        }
        Integer inserted = transaction.execute(status -> jdbc.update(
                "insert into identity.shared_signup (application_id, state, generation, ticket_hash, "
                        + "ticket_expires_at, owner_hmac) values (?, 'NOT_STARTED', ?, ?, ?, ?) "
                        + "on conflict (application_id) do nothing",
                record.applicationId(), record.generation(), record.ticketHash(),
                utc(record.ticketExpiresAt()), record.ownerHmac()));
        return Objects.requireNonNull(inserted) == 1;
    }

    @Override
    public Optional<SharedSignupRecord> find(String applicationId) {
        return Objects.requireNonNull(transaction.execute(status -> read(applicationId)));
    }

    @Override
    public boolean reissue(String applicationId, int expectedGeneration, String ownerHmac,
                           String newTicketHash, Instant newTicketExpiresAt) {
        Integer updated = transaction.execute(status -> jdbc.update(
                "update identity.shared_signup set generation = generation + 1, ticket_hash = ?, "
                        + "ticket_expires_at = ?, updated_at = CURRENT_TIMESTAMP "
                        + "where application_id = ? and state = 'NOT_STARTED' and generation = ? and owner_hmac = ?",
                newTicketHash, utc(newTicketExpiresAt), applicationId, expectedGeneration, ownerHmac));
        return Objects.requireNonNull(updated) == 1;
    }

    @Override
    public StartResult start(StartCommand command) {
        // The bcrypt work happens before the row lock is taken, so a slow hash never holds the lock.
        String encoded = passwords.encode(command.rawPassword());
        try {
            return Objects.requireNonNull(transaction.execute(status -> {
                PlatformAccountEntity account = PlatformAccountEntity.createPending(command.email());
                int claimed = jdbc.update(
                        "update identity.shared_signup set state = 'IN_PROGRESS', account_id = ?, "
                                + "updated_at = CURRENT_TIMESTAMP "
                                + "where application_id = ? and state = 'NOT_STARTED' and generation = ? "
                                + "and ticket_hash = ? and owner_hmac = ? "
                                + "and ticket_expires_at > (?::timestamptz + make_interval(secs => ?))",
                        account.getId(), command.applicationId(), command.generation(), command.ticketHash(),
                        command.ownerHmac(), utc(command.at()), (double) command.deltaSeconds());
                if (claimed == 1) {
                    if (credentials.existsByLoginId(command.loginId())) {
                        status.setRollbackOnly();
                        return new StartResult(StartOutcome.CONFLICT, null);
                    }
                    // The foreign key is deferred, so the account may be inserted after the claim.
                    accounts.saveAndFlush(account);
                    credentials.saveAndFlush(
                            PasswordCredentialEntity.create(account.getId(), command.loginId(), encoded));
                    return new StartResult(StartOutcome.STARTED, account.getId());
                }
                // Zero rows: nothing was written. Re-read to tell a retry from a conflict (contract §3.11.3).
                return classifyUnclaimed(command);
            }));
        } catch (DataIntegrityViolationException failure) {
            if (IdentityConstraintViolationTranslator.isPasswordCredentialLoginIdViolation(failure)) {
                return new StartResult(StartOutcome.CONFLICT, null);
            }
            throw failure;
        }
    }

    private StartResult classifyUnclaimed(StartCommand command) {
        Optional<SharedSignupRecord> found = read(command.applicationId());
        if (found.isEmpty()) {
            return new StartResult(StartOutcome.NOT_FOUND, null);
        }
        SharedSignupRecord row = found.get();
        boolean sameRequest = equalsConstantTime(row.ownerHmac(), command.ownerHmac())
                && row.generation() == command.generation()
                && equalsConstantTime(row.ticketHash(), command.ticketHash());
        if (!sameRequest) {
            return new StartResult(StartOutcome.CONFLICT, null);
        }
        if (row.state() == State.NOT_STARTED) {
            boolean expired = !row.ticketExpiresAt().isAfter(command.at().plusSeconds(command.deltaSeconds()));
            return new StartResult(expired ? StartOutcome.EXPIRED : StartOutcome.CONFLICT, null);
        }
        if (!sameAccountInput(row.accountId(), command)) {
            return new StartResult(StartOutcome.CONFLICT, null);
        }
        return new StartResult(
                row.state() == State.COMPLETED ? StartOutcome.COMPLETED : StartOutcome.IN_PROGRESS, row.accountId());
    }

    /** Same email and password as the first call, compared against what was stored (Carelog loadMatching). */
    private boolean sameAccountInput(UUID accountId, StartCommand command) {
        Optional<PlatformAccountEntity> account = accounts.findByIdForSessionReplacement(accountId);
        Optional<PasswordCredentialEntity> credential = credentials.findByIdForRegistration(accountId);
        if (account.isEmpty() || credential.isEmpty()) {
            throw new IllegalStateException("Shared signup account is missing");
        }
        return command.email().equals(account.get().getPrimaryEmail())
                && command.loginId().equals(credential.get().getLoginId())
                && passwords.matches(command.rawPassword(), credential.get().getPasswordHash());
    }

    @Override
    public CompleteResult complete(String applicationId) {
        return Objects.requireNonNull(transaction.execute(status -> {
            List<SharedSignupRecord> rows = jdbc.query(SELECT_ROW + " for update", ROW_MAPPER, applicationId);
            if (rows.isEmpty()) {
                return new CompleteResult(CompleteOutcome.NOT_FOUND, null);
            }
            SharedSignupRecord row = rows.getFirst();
            if (row.state() == State.COMPLETED) {
                return new CompleteResult(CompleteOutcome.COMPLETED, row.accountId());
            }
            if (row.state() == State.NOT_STARTED) {
                return new CompleteResult(CompleteOutcome.NOT_STARTED, null);
            }
            PlatformAccountEntity account = accounts.findByIdForSessionReplacement(row.accountId())
                    .orElseThrow(() -> new IllegalStateException("Shared signup account is missing"));
            if (account.getStatus() != AccountStatus.INACTIVE) {
                throw new IllegalStateException("Shared signup account is not pending");
            }
            // The one existing INACTIVE to ACTIVE transition. devAiAccess is not read or written.
            account.activatePendingRegistration();
            accounts.saveAndFlush(account);
            int updated = jdbc.update(
                    "update identity.shared_signup set state = 'COMPLETED', updated_at = CURRENT_TIMESTAMP "
                            + "where application_id = ? and state = 'IN_PROGRESS' and account_id = ?",
                    applicationId, row.accountId());
            if (updated != 1) {
                throw new IllegalStateException("Shared signup completion failed");
            }
            return new CompleteResult(CompleteOutcome.COMPLETED, row.accountId());
        }));
    }

    private Optional<SharedSignupRecord> read(String applicationId) {
        return jdbc.query(SELECT_ROW, ROW_MAPPER, applicationId).stream().findFirst();
    }

    private static final org.springframework.jdbc.core.RowMapper<SharedSignupRecord> ROW_MAPPER =
            (rs, rowNum) -> new SharedSignupRecord(
                    rs.getString("application_id"),
                    rs.getObject("account_id", UUID.class),
                    State.valueOf(rs.getString("state")),
                    rs.getInt("generation"),
                    rs.getString("ticket_hash"),
                    rs.getObject("ticket_expires_at", OffsetDateTime.class).toInstant(),
                    rs.getString("owner_hmac"));

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static boolean equalsConstantTime(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
