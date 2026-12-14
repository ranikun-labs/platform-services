package com.ranikunlabs.platform.identity.signup;

import com.ranikunlabs.platform.identity.IdentityModuleConfiguration;
import com.ranikunlabs.platform.identity.TestPostgres;
import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.adapter.persistence.JdbcSharedSignupStore;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PasswordCredentialJpaRepository;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityProjectionPort;
import com.ranikunlabs.platform.identity.application.signup.OwnerBindingHasher;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupException;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupException.Reason;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.Reservation;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.SignupResult;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.SignupStateKind;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Shared signup against a real PostgreSQL schema (contract §3.11, RPL-464). Covers the races, the idempotent
 * retries, the partial-failure recovery, and the expiry boundary that the contract's section 3.11.8 asks for.
 * The service clock is controlled here; the feature switch of the real application stays OFF by default.
 */
@SpringBootTest(
        classes = SharedSignupIntegrationTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "spring.flyway.enabled=false",
                "spring.jpa.hibernate.ddl-auto=validate",
                "platform.identity.auth.enabled=true",
                "platform.identity.persistence.enabled=true",
                "platform.identity.redis-host=localhost",
                "platform.identity.redis-port=6379",
                "platform.identity.redis-key-prefix=test:identity:",
                "jwt.secret-key=01234567890123456789012345678901",
                "jwt.access-token-validity=900000",
                "jwt.refresh-token-validity=1209600000",
                "platform.identity.shared-signup.enabled=true",
                // Dummy test-only values. No real key or secret is used anywhere in this repository.
                "platform.identity.shared-signup.owner-hmac-key=" + SharedSignupIntegrationTest.DUMMY_KEY,
                "platform.identity.shared-signup.beta-service-secret=test-only-dummy-beta-service-secret-0000",
                "platform.identity.shared-signup.expiry-safety-seconds=30"
        }
)
class SharedSignupIntegrationTest {

    static final String DUMMY_KEY = "test-only-dummy-owner-hmac-key-000000";
    private static final long DELTA = 30L;
    private static final String PASSWORD = "correct-horse-1";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static TestPostgres postgres;

    @Autowired JdbcSharedSignupStore store;
    @Autowired PlatformAccountJpaRepository accounts;
    @Autowired PasswordCredentialJpaRepository credentials;
    @Autowired PasswordEncoder passwords;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired DataSource dataSource;
    @Autowired SharedSignupService realService;

    private final OwnerBindingHasher hasher = new OwnerBindingHasher(DUMMY_KEY.getBytes(StandardCharsets.UTF_8));
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-14T00:00:00Z"));

    @BeforeAll
    static void startDatabase() {
        postgres = TestPostgres.start();
        Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME)
                .createSchemas(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void stopDatabase() {
        postgres.close();
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        // The context is created after @BeforeAll has started the database.
        registry.add("platform.identity.datasource.url", () -> postgres.jdbcUrl());
        registry.add("platform.identity.datasource.username", () -> postgres.username());
        registry.add("platform.identity.datasource.password", () -> postgres.password());
    }

    // ---- composition ----

    @Test
    void enabledCompositionWiresTheServiceWithTheMigratedTable() {
        assertThat(realService).isNotNull();
        assertThat(new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from identity.shared_signup", Integer.class)).isNotNull();
    }

    // ---- reserveSignup ----

    @Test
    void reserveCreatesGenerationOneAndASameInputRetryReturnsTheStoredValuesWithoutExtendingExpiry() {
        SharedSignupService service = service();
        String app = newApplicationId();
        String email = uniqueEmail();
        Instant expiry = clock.instant().plus(Duration.ofHours(24));
        String hash = SharedSignupService.sha256Hex("ticket-1");

        Reservation first = service.reserveSignup(app, email, hash, expiry, 0);
        assertThat(first.generation()).isEqualTo(1);
        assertThat(first.ticketHash()).isEqualTo(hash);
        assertThat(first.ticketExpiresAt()).isEqualTo(expiry.truncatedTo(ChronoUnit.MICROS));

        clock.advance(Duration.ofHours(1));
        Reservation retry = service.reserveSignup(app, email, hash, expiry, 0);
        assertThat(retry).isEqualTo(first);
        assertThat(rowCount(app)).isEqualTo(1);
        assertThat(expiryOf(app)).isEqualTo(first.ticketExpiresAt());

        // A different expiry is a different request. It is refused and the stored expiry is not extended.
        assertThatThrownBy(() -> service.reserveSignup(app, email, hash, expiry.plusSeconds(60), 0))
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CONFLICT));
        assertThat(expiryOf(app)).isEqualTo(first.ticketExpiresAt());
    }

    @Test
    void reserveRefusesDifferentInputsAndOutOfRangeExpiry() {
        SharedSignupService service = service();
        String app = newApplicationId();
        String email = uniqueEmail();
        Instant expiry = clock.instant().plus(Duration.ofHours(23));
        String hash = SharedSignupService.sha256Hex("ticket-a");
        service.reserveSignup(app, email, hash, expiry, 0);

        assertThatThrownBy(() -> service.reserveSignup(app, uniqueEmail(), hash, expiry, 0)).isInstanceOf(SharedSignupException.class);
        assertThatThrownBy(() -> service.reserveSignup(app, email, SharedSignupService.sha256Hex("other"), expiry, 0))
                .isInstanceOf(SharedSignupException.class);

        String fresh = newApplicationId();
        assertInvalid(() -> service.reserveSignup(fresh, email, hash, clock.instant().plus(Duration.ofHours(25)), 0));
        assertInvalid(() -> service.reserveSignup(fresh, email, hash, clock.instant().minusSeconds(1), 0));
        assertInvalid(() -> service.reserveSignup(fresh, email, hash, expiry, 1));
        assertThat(rowCount(fresh)).isZero();
    }

    @Test
    void concurrentReservesOfTheSameInputAgreeAndCreateOneRow() throws Exception {
        SharedSignupService service = service();
        String app = newApplicationId();
        String email = uniqueEmail();
        Instant expiry = clock.instant().plus(Duration.ofHours(20));
        String hash = SharedSignupService.sha256Hex("ticket-race");

        List<Reservation> results = runConcurrently(
                () -> service.reserveSignup(app, email, hash, expiry, 0),
                () -> service.reserveSignup(app, email, hash, expiry, 0));

        assertThat(results).hasSize(2);
        assertThat(results.get(0)).isEqualTo(results.get(1));
        assertThat(rowCount(app)).isEqualTo(1);
    }

    @Test
    void concurrentReservesOfDifferentInputsLetExactlyOneWin() throws Exception {
        SharedSignupService service = service();
        String app = newApplicationId();
        Instant expiry = clock.instant().plus(Duration.ofHours(20));
        String emailA = uniqueEmail();
        String emailB = uniqueEmail();

        List<Object> outcomes = runConcurrentlyCatching(
                () -> service.reserveSignup(app, emailA, SharedSignupService.sha256Hex("a"), expiry, 0),
                () -> service.reserveSignup(app, emailB, SharedSignupService.sha256Hex("b"), expiry, 0));

        assertThat(outcomes.stream().filter(o -> o instanceof Reservation).count()).isEqualTo(1);
        assertThat(outcomes.stream().filter(o -> o instanceof SharedSignupException e && e.reason() == Reason.CONFLICT).count())
                .isEqualTo(1);
        assertThat(rowCount(app)).isEqualTo(1);
    }

    // ---- start, retry, complete ----

    @Test
    void startCreatesOneInactiveAccountAndASameRequestRetryReturnsTheSameAccount() {
        SharedSignupService service = service();
        Fixture f = reserved(service);

        SignupResult first = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);
        assertThat(first.completed()).isFalse();
        assertThat(accountStatus(first.accountId())).isEqualTo("INACTIVE");
        assertThat(stateOf(f.app)).isEqualTo("IN_PROGRESS");
        assertThat(accountIdOf(f.app)).isEqualTo(first.accountId());

        SignupResult retry = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);
        assertThat(retry.accountId()).isEqualTo(first.accountId());
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
        assertThat(credentialCountForLogin(f.email)).isEqualTo(1);
    }

    @Test
    void startWithADifferentPasswordWrongTicketOrWrongEmailIsRefused() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        SignupResult first = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);

        assertConflict(() -> service.startSignup(f.app, 1, f.ticket, f.email, "another-password-2"));
        assertConflict(() -> service.startSignup(f.app, 1, "some-other-ticket", f.email, PASSWORD));
        assertConflict(() -> service.startSignup(f.app, 2, f.ticket, f.email, PASSWORD));
        assertConflict(() -> service.startSignup(f.app, 1, f.ticket, uniqueEmail(), PASSWORD));
        assertThat(accountIdOf(f.app)).isEqualTo(first.accountId());
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
    }

    @Test
    void startOnAnUnreservedApplicationIsRefusedWithoutWriting() {
        SharedSignupService service = service();
        String app = newApplicationId();
        assertThatThrownBy(() -> service.startSignup(app, 1, "ticket", uniqueEmail(), PASSWORD))
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NOT_FOUND));
        assertThat(rowCount(app)).isZero();
    }

    @Test
    void concurrentStartsOfTheSameRequestCreateExactlyOneAccount() throws Exception {
        SharedSignupService service = service();
        Fixture f = reserved(service);

        List<SignupResult> results = runConcurrently(
                () -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD),
                () -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD));

        assertThat(results.get(0).accountId()).isEqualTo(results.get(1).accountId());
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
        assertThat(credentialCountForLogin(f.email)).isEqualTo(1);
        assertThat(stateOf(f.app)).isEqualTo("IN_PROGRESS");
    }

    @Test
    void concurrentStartsWithDifferentPasswordsCreateOneAccountAndRefuseTheOther() throws Exception {
        SharedSignupService service = service();
        Fixture f = reserved(service);

        List<Object> outcomes = runConcurrentlyCatching(
                () -> service.startSignup(f.app, 1, f.ticket, f.email, "first-password-1"),
                () -> service.startSignup(f.app, 1, f.ticket, f.email, "second-password-2"));

        assertThat(outcomes.stream().filter(o -> o instanceof SignupResult).count()).isEqualTo(1);
        assertThat(outcomes.stream().filter(o -> o instanceof SharedSignupException e && e.reason() == Reason.CONFLICT).count())
                .isEqualTo(1);
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
    }

    @Test
    void reissueAndSignupRaceYieldsExactlyOneAccountOrNoneAndNeverBoth() throws Exception {
        for (int round = 0; round < 8; round++) {
            SharedSignupService service = service();
            Fixture f = reserved(service);
            String newTicket = "ticket-reissued-" + round;
            Instant newExpiry = clock.instant().plus(Duration.ofHours(22));

            List<Object> outcomes = runConcurrentlyCatching(
                    () -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD),
                    () -> service.reissueTicket(f.app, f.email, 1, SharedSignupService.sha256Hex(newTicket), newExpiry));

            boolean signupWon = outcomes.get(0) instanceof SignupResult;
            boolean reissueWon = outcomes.get(1) instanceof Reservation;
            assertThat(signupWon ^ reissueWon).as("exactly one side wins in round %d", round).isTrue();
            if (signupWon) {
                assertThat(stateOf(f.app)).isEqualTo("IN_PROGRESS");
                assertThat(generationOf(f.app)).isEqualTo(1);
                assertThat(accountCountForEmail(f.email)).isEqualTo(1);
            } else {
                assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");
                assertThat(generationOf(f.app)).isEqualTo(2);
                assertThat(accountCountForEmail(f.email)).isZero();
                // The previous generation can never start, the new one can.
                assertConflict(() -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD));
                assertThat(service.startSignup(f.app, 2, newTicket, f.email, PASSWORD).accountId()).isNotNull();
                assertThat(accountCountForEmail(f.email)).isEqualTo(1);
            }
        }
    }

    @Test
    void reissueIsRefusedOnceStartedAndARetryOfTheSameReissueIsIdempotent() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        String newHash = SharedSignupService.sha256Hex("ticket-2");
        Instant newExpiry = clock.instant().plus(Duration.ofHours(10));

        Reservation reissued = service.reissueTicket(f.app, f.email, 1, newHash, newExpiry);
        assertThat(reissued.generation()).isEqualTo(2);
        clock.advance(Duration.ofMinutes(5));
        assertThat(service.reissueTicket(f.app, f.email, 1, newHash, newExpiry)).isEqualTo(reissued);
        assertThat(generationOf(f.app)).isEqualTo(2);
        assertThat(expiryOf(f.app)).isEqualTo(newExpiry.truncatedTo(ChronoUnit.MICROS));

        service.startSignup(f.app, 2, "ticket-2", f.email, PASSWORD);
        assertConflict(() -> service.reissueTicket(f.app, f.email, 2, SharedSignupService.sha256Hex("ticket-3"), newExpiry));
        assertThatThrownBy(() -> service.reissueTicket(f.app, uniqueEmail(), 1, newHash, newExpiry))
                .isInstanceOf(SharedSignupException.class);
        assertThat(generationOf(f.app)).isEqualTo(2);
    }

    @Test
    void expiryBoundaryRefusesAtExactlyAtPlusDeltaAndAcceptsJustBefore() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        Instant expiry = expiryOf(f.app);

        // ticket_expires_at = at + delta is refused.
        clock.set(expiry.minusSeconds(DELTA));
        assertThatThrownBy(() -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD))
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.EXPIRED));
        assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");
        assertThat(accountCountForEmail(f.email)).isZero();

        // One microsecond earlier is accepted.
        clock.set(expiry.minusSeconds(DELTA).minus(1, ChronoUnit.MICROS));
        assertThat(service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId()).isNotNull();
    }

    @Test
    void completeActivatesThroughTheExistingTransitionAndLeavesDevAiAccessUntouched() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        UUID account = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId();
        long versionBefore = accountVersion(account);

        SignupResult done = service.completeSignup(f.app);
        assertThat(done.completed()).isTrue();
        assertThat(done.accountId()).isEqualTo(account);
        assertThat(accountStatus(account)).isEqualTo("ACTIVE");
        assertThat(stateOf(f.app)).isEqualTo("COMPLETED");
        assertThat(devAiAccess(account)).isNull();
        assertThat(accountVersion(account)).isEqualTo(versionBefore);

        // Idempotent: complete again, and a start retry of the same request both report the same account.
        assertThat(service.completeSignup(f.app).accountId()).isEqualTo(account);
        SignupResult retry = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);
        assertThat(retry.completed()).isTrue();
        assertThat(retry.accountId()).isEqualTo(account);
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
    }

    @Test
    void completeBeforeStartAndForUnknownApplicationsIsRefused() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        assertConflict(() -> service.completeSignup(f.app));
        assertThatThrownBy(() -> service.completeSignup(newApplicationId()))
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NOT_FOUND));
        assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");
    }

    // ---- partial failure and recovery ----

    @Test
    void failureInsideTheStartTransactionRollsBackAndTheRetryContinuesCleanly() {
        AtomicBoolean fail = new AtomicBoolean(true);
        var delegate = AdditionalAnswers.delegatesTo(credentials);
        PasswordCredentialJpaRepository failing = mock(PasswordCredentialJpaRepository.class, invocation -> {
            if (invocation.getMethod().getName().equals("saveAndFlush") && fail.getAndSet(false)) {
                throw new DataIntegrityViolationException("synthetic failure before the credential is saved");
            }
            return delegate.answer(invocation);
        });
        JdbcSharedSignupStore flaky = new JdbcSharedSignupStore(accounts, failing, passwords,
                new JdbcTemplate(dataSource), transactionManager);
        SharedSignupService service = new SharedSignupService(flaky, hasher, clock, DELTA);
        Fixture f = reserved(service);

        assertThatThrownBy(() -> service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD))
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.UNAVAILABLE));
        // Everything rolled back together: still NOT_STARTED, no account, no credential.
        assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");
        assertThat(accountIdOf(f.app)).isNull();
        assertThat(accountCountForEmail(f.email)).isZero();
        assertThat(credentialCountForLogin(f.email)).isZero();

        UUID account = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId();
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
        assertThat(accountIdOf(f.app)).isEqualTo(account);
    }

    @Test
    void crashAfterStartBeforeCompleteResumesWithTheSameAccountId() {
        Fixture f = reserved(service());
        UUID account = service().startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId();
        // "Crash": nothing completes. A fresh service instance resumes with the same input.
        SharedSignupService afterRestart = service();
        assertThat(afterRestart.getSignupState(f.app, f.email).kind()).isEqualTo(SignupStateKind.IN_PROGRESS);
        assertThat(afterRestart.startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId()).isEqualTo(account);
        assertThat(afterRestart.completeSignup(f.app).accountId()).isEqualTo(account);
        assertThat(accountStatus(account)).isEqualTo("ACTIVE");
        assertThat(accountCountForEmail(f.email)).isEqualTo(1);
    }

    @Test
    void failureWhileCompletingRollsBackBothSidesAndTheRetryCompletes() {
        AtomicBoolean fail = new AtomicBoolean(true);
        JdbcTemplate flakyJdbc = new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.contains("set state = 'COMPLETED'") && fail.getAndSet(false)) {
                    throw new DataIntegrityViolationException("synthetic failure before the row is completed");
                }
                return super.update(sql, args);
            }
        };
        JdbcSharedSignupStore flaky = new JdbcSharedSignupStore(accounts, credentials, passwords, flakyJdbc, transactionManager);
        SharedSignupService service = new SharedSignupService(flaky, hasher, clock, DELTA);
        Fixture f = reserved(service);
        UUID account = service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD).accountId();

        assertThatThrownBy(() -> service.completeSignup(f.app)).isInstanceOf(SharedSignupException.class);
        assertThat(accountStatus(account)).isEqualTo("INACTIVE");
        assertThat(stateOf(f.app)).isEqualTo("IN_PROGRESS");

        assertThat(service.completeSignup(f.app).accountId()).isEqualTo(account);
        assertThat(accountStatus(account)).isEqualTo("ACTIVE");
        assertThat(stateOf(f.app)).isEqualTo("COMPLETED");
    }

    @Test
    void aTakenLoginIdRefusesAndLeavesTheTicketUnconsumed() {
        SharedSignupService service = service();
        Fixture first = reserved(service);
        service.startSignup(first.app, 1, first.ticket, first.email, PASSWORD);
        // A second application for the same email address cannot create a second login.
        String app = newApplicationId();
        Instant expiry = clock.instant().plus(Duration.ofHours(5));
        service.reserveSignup(app, first.email, SharedSignupService.sha256Hex("t2"), expiry, 0);

        assertConflict(() -> service.startSignup(app, 1, "t2", first.email, PASSWORD));
        assertThat(stateOf(app)).isEqualTo("NOT_STARTED");
        assertThat(accountIdOf(app)).isNull();
        assertThat(accountCountForEmail(first.email)).isEqualTo(1);
    }

    // ---- getSignupState ----

    @Test
    void getSignupStateReturnsAllFiveValuesAndOnlyCompletedCarriesTheAccountId() {
        SharedSignupService service = service();
        String email = uniqueEmail();
        String app = newApplicationId();

        assertThat(service.getSignupState(app, email).kind()).isEqualTo(SignupStateKind.NONE);

        service.reserveSignup(app, email, SharedSignupService.sha256Hex("t"), clock.instant().plus(Duration.ofHours(3)), 0);
        var notStarted = service.getSignupState(app, email);
        assertThat(notStarted.kind()).isEqualTo(SignupStateKind.NOT_STARTED);
        assertThat(notStarted.accountId()).isNull();

        UUID account = service.startSignup(app, 1, "t", email, PASSWORD).accountId();
        var inProgress = service.getSignupState(app, email);
        assertThat(inProgress.kind()).isEqualTo(SignupStateKind.IN_PROGRESS);
        assertThat(inProgress.accountId()).isNull();

        service.completeSignup(app);
        var completed = service.getSignupState(app, email);
        assertThat(completed.kind()).isEqualTo(SignupStateKind.COMPLETED);
        assertThat(completed.accountId()).isEqualTo(account);
    }

    @Test
    void getSignupStateIsUnknownForAnOwnerMismatchAndNeverRevealsTheRow() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);
        service.completeSignup(f.app);

        var other = service.getSignupState(f.app, uniqueEmail());
        assertThat(other.kind()).isEqualTo(SignupStateKind.UNKNOWN);
        assertThat(other.accountId()).isNull();
        assertThat(service.getSignupState(f.app, "not an email").kind()).isEqualTo(SignupStateKind.UNKNOWN);
        assertThat(service.getSignupState("short", f.email).kind()).isEqualTo(SignupStateKind.UNKNOWN);
    }

    @Test
    void getSignupStateFailsClosedToUnknownWhenTheStoreIsUnreadable() {
        JdbcTemplate broken = new JdbcTemplate(dataSource) {
            @Override
            public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> rowMapper, Object... args) {
                throw new org.springframework.dao.QueryTimeoutException("synthetic timeout");
            }
        };
        JdbcSharedSignupStore unreadable = new JdbcSharedSignupStore(accounts, credentials, passwords, broken, transactionManager);
        SharedSignupService service = new SharedSignupService(unreadable, hasher, clock, DELTA);
        assertThat(service.getSignupState(newApplicationId(), uniqueEmail()).kind()).isEqualTo(SignupStateKind.UNKNOWN);
    }

    // ---- database invariants ----

    @Test
    void databaseRefusesInconsistentOrBackwardsUpdates() {
        SharedSignupService service = service();
        Fixture f = reserved(service);
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        assertThatThrownBy(() -> jdbc.update("update identity.shared_signup set owner_hmac = ? where application_id = ?",
                "a".repeat(64), f.app)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("update identity.shared_signup set state = 'IN_PROGRESS' where application_id = ?",
                f.app)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("update identity.shared_signup set state = 'BOGUS' where application_id = ?",
                f.app)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("update identity.shared_signup set generation = 0 where application_id = ?",
                f.app)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");

        service.startSignup(f.app, 1, f.ticket, f.email, PASSWORD);
        assertThatThrownBy(() -> jdbc.update(
                "update identity.shared_signup set state = 'NOT_STARTED', account_id = null where application_id = ?",
                f.app)).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }

    @Test
    void aClaimedRowWithoutAnAccountCannotCommit() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        SharedSignupService service = service();
        Fixture f = reserved(service);
        assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> jdbc.update(
                        "update identity.shared_signup set state = 'IN_PROGRESS', account_id = ? where application_id = ?",
                        UUID.randomUUID(), f.app)))
                .isInstanceOf(RuntimeException.class);
        assertThat(stateOf(f.app)).isEqualTo("NOT_STARTED");
    }

    // ---- helpers ----

    private SharedSignupService service() {
        return new SharedSignupService(store, hasher, clock, DELTA);
    }

    private record Fixture(String app, String email, String ticket) {
    }

    private Fixture reserved(SharedSignupService service) {
        String app = newApplicationId();
        String email = uniqueEmail();
        String ticket = "ticket-" + UUID.randomUUID();
        service.reserveSignup(app, email, SharedSignupService.sha256Hex(ticket), clock.instant().plus(Duration.ofHours(24)), 0);
        return new Fixture(app, email, ticket);
    }

    private static String newApplicationId() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String uniqueEmail() {
        return "user-" + UUID.randomUUID() + "@example.test";
    }

    private static void assertConflict(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CONFLICT));
    }

    private static void assertInvalid(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(SharedSignupException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_REQUEST));
    }

    private int rowCount(String app) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from identity.shared_signup where application_id = ?", Integer.class, app);
    }

    private String stateOf(String app) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select state from identity.shared_signup where application_id = ?", String.class, app);
    }

    private int generationOf(String app) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select generation from identity.shared_signup where application_id = ?", Integer.class, app);
    }

    private UUID accountIdOf(String app) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select account_id from identity.shared_signup where application_id = ?", UUID.class, app);
    }

    private Instant expiryOf(String app) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select ticket_expires_at from identity.shared_signup where application_id = ?",
                java.time.OffsetDateTime.class, app).toInstant();
    }

    private int accountCountForEmail(String email) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from identity.platform_accounts where primary_email = ?", Integer.class, email);
    }

    private int credentialCountForLogin(String login) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select count(*) from identity.password_credentials where login_id = ?", Integer.class, login);
    }

    private String accountStatus(UUID account) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select status from identity.platform_accounts where id = ?", String.class, account);
    }

    private long accountVersion(UUID account) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select version from identity.platform_accounts where id = ?", Long.class, account);
    }

    private String devAiAccess(UUID account) {
        return new JdbcTemplate(dataSource).queryForObject(
                "select dev_ai_access from identity.platform_accounts where id = ?", String.class, account);
    }

    @SafeVarargs
    private static <T> List<T> runConcurrently(Callable<T>... tasks) throws Exception {
        List<Object> raw = runConcurrentlyCatching(tasks);
        List<T> results = new ArrayList<>();
        for (Object item : raw) {
            if (item instanceof Throwable failure) {
                throw new AssertionError("unexpected failure: " + failure, failure);
            }
            @SuppressWarnings("unchecked") T value = (T) item;
            results.add(value);
        }
        return results;
    }

    /** Starts every task behind one gate so they overlap; returns each result or the exception it threw. */
    @SafeVarargs
    private static <T> List<Object> runConcurrentlyCatching(Callable<? extends T>... tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.length);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<? extends T> task : tasks) {
                futures.add(executor.submit(() -> {
                    gate.await();
                    try {
                        return task.call();
                    } catch (Exception failure) {
                        return failure;
                    }
                }));
            }
            gate.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    /** A clock the tests move by hand. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration duration) {
            now.updateAndGet(current -> current.plus(duration));
        }

        void set(Instant value) {
            now.set(value);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({IdentityModuleConfiguration.class, SharedSignupTestConfiguration.class})
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SharedSignupTestConfiguration {
        @Bean
        CRMIdentityProjectionPort crmIdentityProjectionPort() {
            return mock(CRMIdentityProjectionPort.class);
        }

        @Bean
        StringRedisTemplate stringRedisTemplate() {
            return mock(StringRedisTemplate.class);
        }
    }
}
