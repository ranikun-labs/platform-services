package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.IllegalAccountStatusTransitionException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatusRules;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The single place where account status changes (contract §3.4, RPL-447).
 *
 * <p>Block order: the DynamoDB mirror is written first (one conditional UpdateItem that carries the
 * status, version, and both markers), then the Aurora row is committed. If the mirror write fails,
 * Aurora is not committed. If the Aurora commit fails, the mirror stays blocked and is not rolled back.
 *
 * <p>Unblock order: Aurora is committed first, then the mirror is set to ACTIVE under a version
 * condition. Markers are never lowered.
 */
public class AccountStatusTransitionService {

    /** Bounded retries for conditional-write conflicts (contract T28). */
    public static final int MAX_CONDITION_ATTEMPTS = 3;

    private final AccountStatusLedgerPort ledger;
    private final AccountStatusMirrorPort mirror;
    private final TokenSessionPort tokenSessions;
    private final Clock clock;
    private final long clockSkewSeconds;

    public AccountStatusTransitionService(
            AccountStatusLedgerPort ledger,
            AccountStatusMirrorPort mirror,
            TokenSessionPort tokenSessions,
            Clock clock,
            long clockSkewSeconds
    ) {
        if (clockSkewSeconds < 0) {
            throw new IllegalArgumentException("clockSkewSeconds must not be negative");
        }
        this.ledger = Objects.requireNonNull(ledger);
        this.mirror = Objects.requireNonNull(mirror);
        this.tokenSessions = Objects.requireNonNull(tokenSessions);
        this.clock = Objects.requireNonNull(clock);
        this.clockSkewSeconds = clockSkewSeconds;
    }

    /**
     * Blocks an ACTIVE account (ACTIVE -> SUSPENDED), then deletes its product refresh sessions.
     *
     * @throws IllegalAccountStatusTransitionException when the current state is not ACTIVE
     * @throws AccountStatusStoreException when the mirror write fails; Aurora is not committed
     */
    public void block(UUID accountId) {
        Objects.requireNonNull(accountId);
        ledger.withLockedAccount(accountId, locked -> {
            requireTransition(locked, AccountStatus.SUSPENDED);
            long newVersion = writeBlockToMirror(accountId, AccountStatus.SUSPENDED, locked.version(), true);
            locked.recordTransition(AccountStatus.SUSPENDED, newVersion);
            return Boolean.TRUE;
        });
        // Aurora is committed at this point. Deleting sessions is a separate step.
        tokenSessions.deleteForAccount(accountId);
    }

    /**
     * Unblocks a SUSPENDED account (SUSPENDED -> ACTIVE).
     *
     * @return {@link UnblockResult#COMPLETED} when both Aurora and the mirror are ACTIVE;
     *         {@link UnblockResult#AURORA_COMMITTED_MIRROR_NOT_RESTORED} when Aurora is ACTIVE but the mirror
     *         was not updated (condition mismatch or storage failure). The second case is left to reconciliation.
     */
    public UnblockResult unblock(UUID accountId) {
        Objects.requireNonNull(accountId);
        long newVersion = ledger.withLockedAccount(accountId, locked -> {
            if (locked.status() == AccountStatus.ACTIVE) {
                // T50 recovery: an earlier release committed Aurora ACTIVE but failed its mirror step. Only the
                // mirror is restored, at Aurora's version, and only when it is still SUSPENDED at or before it.
                requireRecoverableMirror(accountId, locked.version());
                return locked.version();
            }
            requireTransition(locked, AccountStatus.ACTIVE);
            long next = locked.version() + 1;
            locked.recordTransition(AccountStatus.ACTIVE, next);
            return next;
        });
        return restoreMirror(accountId, newVersion)
                ? UnblockResult.COMPLETED
                : UnblockResult.AURORA_COMMITTED_MIRROR_NOT_RESTORED;
    }

    public enum UnblockResult {
        COMPLETED,
        AURORA_COMMITTED_MIRROR_NOT_RESTORED
    }

    /**
     * Writes the blocked state and markers to the mirror and returns the version it stored.
     *
     * @param advance when true, the new version is {@code max(auroraVersion, mirrorVersion) + 1} so it
     *                always exceeds the mirror's previous version. When false (reconciliation), the
     *                Aurora version is written as is.
     */
    long writeBlockToMirror(UUID accountId, AccountStatus targetStatus, long auroraVersion, boolean advance) {
        for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
            // Target is recomputed on every attempt so that a retry never lowers a marker.
            long target = nowEpochSeconds() + clockSkewSeconds;
            Optional<AccountStatusMirror> current = mirror.read(accountId);
            if (current.isEmpty()) {
                long newVersion = advance ? auroraVersion + 1 : auroraVersion;
                AccountStatusMirror next = new AccountStatusMirror(targetStatus, newVersion, target, target);
                if (mirror.createIfAbsent(accountId, next)) {
                    return newVersion;
                }
                continue;
            }
            AccountStatusMirror stored = current.get();
            // When the mirror is ahead of Aurora, the write still happens at max(Aurora, mirror) + 1 (I1 newV).
            // Refusing it would leave a grant-capable ACTIVE mirror in place (block direction must converge).
            long newVersion = advance || stored.version() > auroraVersion
                    ? Math.max(auroraVersion, stored.version()) + 1
                    : auroraVersion;
            AccountStatusMirror next = new AccountStatusMirror(
                    targetStatus,
                    newVersion,
                    Math.max(orZero(stored.revokedAfter()), target),
                    Math.max(orZero(stored.mcpRevokedAfter()), target));
            if (mirror.replaceIfUnchanged(accountId, stored, next)) {
                return newVersion;
            }
        }
        throw new AccountStatusMirrorConflictException(MAX_CONDITION_ATTEMPTS);
    }

    private void requireRecoverableMirror(UUID accountId, long auroraVersion) {
        Optional<AccountStatusMirror> stored = mirror.read(accountId);
        if (stored.isEmpty()
                || stored.get().status() != AccountStatus.SUSPENDED
                || stored.get().version() > auroraVersion) {
            throw new IllegalAccountStatusTransitionException(AccountStatus.ACTIVE, AccountStatus.ACTIVE);
        }
    }

    private boolean restoreMirror(UUID accountId, long nextVersion) {
        for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
            try {
                Optional<AccountStatusMirror> stored = mirror.read(accountId);
                if (stored.isEmpty()
                        || stored.get().status() != AccountStatus.SUSPENDED
                        || stored.get().version() > nextVersion) {
                    return false;
                }
                // Exact version condition (I2 readV). A false result means the condition did not hold. Do not retry.
                return mirror.activateIfSuspended(accountId, stored.get().version(), nextVersion);
            } catch (AccountStatusStoreException storageFailure) {
                if (attempt == MAX_CONDITION_ATTEMPTS) {
                    return false;
                }
            }
        }
        return false;
    }

    private static void requireTransition(LockedAccountStatus locked, AccountStatus target) {
        AccountStatus current = locked.status();
        if (!AccountStatusRules.isAllowedTransition(current, target)) {
            throw new IllegalAccountStatusTransitionException(current, target);
        }
    }

    private long nowEpochSeconds() {
        return clock.instant().getEpochSecond();
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }
}
