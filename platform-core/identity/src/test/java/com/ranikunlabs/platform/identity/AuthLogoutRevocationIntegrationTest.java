package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.adapter.persistence.TokenSessionJpaAdapter;
import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityClaims;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityProjectionPort;
import com.ranikunlabs.platform.identity.application.port.LogoutIncompleteException;
import com.ranikunlabs.platform.identity.application.port.TokenBlacklistPort;
import com.ranikunlabs.platform.identity.application.port.TokenLifecycleException;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 로그아웃 폐기 순서·재시도·동시성을 실제 PostgreSQL(JPA 어댑터, 트랜잭션 프록시)로 검증한다.
 * Redis 차단 포트만 가짜다. Docker 가 필요하므로 로컬에 Docker 가 없으면 실행되지 않는다(CI 에서 실행).
 */
@SpringBootTest(
        classes = AuthLogoutRevocationIntegrationTest.TestApplication.class,
        webEnvironment = WebEnvironment.NONE,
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
                "jwt.refresh-token-validity=1209600000"
        }
)
class AuthLogoutRevocationIntegrationTest {

    private static final String ORGANIZATION_ID = "11111111-1111-1111-1111-111111111111";
    private static final String PUBLIC_ID = "22222222-2222-2222-2222-222222222222";
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    @Autowired
    private AuthService authService;
    @Autowired
    private TokenProviderPort tokenProvider;
    @Autowired
    private TokenSessionJpaAdapter tokenSession;
    @Autowired
    private PlatformAccountJpaRepository accounts;
    @Autowired
    private CRMIdentityProjectionPort claimsPort;
    @Autowired
    private RecordingBlacklist blacklist;
    @Autowired
    private DataSource dataSource;

    @BeforeAll
    static void migrateSchema() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME)
                .createSchemas(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("platform.identity.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("platform.identity.datasource.username", POSTGRES::getUsername);
        registry.add("platform.identity.datasource.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void eligibleClaims() {
        blacklist.reset();
        when(claimsPort.getIdentityClaims(any())).thenReturn(
                new CRMIdentityClaims(UUID.fromString(ORGANIZATION_ID), "MANAGER", UUID.fromString(PUBLIC_ID)));
    }

    @Test
    void revocationIsCommittedBeforeTheAccessTokenIsBlacklistedAndOldRefreshIsRejected() {
        UUID accountId = activeAccount();
        String refresh = openSession(accountId);
        String access = accessToken(accountId);
        AtomicInteger sessionsSeenByOtherConnection = new AtomicInteger(-1);
        blacklist.beforeWrite(() -> sessionsSeenByOtherConnection.set(sessionCount(accountId)));

        authService.logout(accountId, access);

        // 차단이 호출된 순간 다른 연결에서 이미 세션이 0건이다(삭제가 커밋되어 있다).
        assertThat(sessionsSeenByOtherConnection.get()).isZero();
        assertThat(blacklist.recorded()).containsExactly(access);
        assertThat(sessionCount(accountId)).isZero();
        assertThatThrownBy(() -> authService.refreshToken(refresh))
                .isInstanceOfSatisfying(TokenLifecycleException.class, error ->
                        assertThat(error.reason()).isEqualTo(TokenLifecycleException.Reason.REFRESH_TOKEN_NOT_FOUND));
    }

    @Test
    void redisFailureLeavesSessionRevokedAndSameRequestRetryCompletesTheBlacklist() {
        UUID accountId = activeAccount();
        String refresh = openSession(accountId);
        String access = accessToken(accountId);
        blacklist.failNext(1);

        assertThatThrownBy(() -> authService.logout(accountId, access))
                .isInstanceOfSatisfying(LogoutIncompleteException.class, error ->
                        assertThat(error.stage()).isEqualTo(LogoutIncompleteException.Stage.TOKEN_BLACKLIST));
        assertThat(sessionCount(accountId)).isZero();
        assertThat(blacklist.recorded()).isEmpty();
        assertThatThrownBy(() -> authService.refreshToken(refresh)).isInstanceOf(TokenLifecycleException.class);

        authService.logout(accountId, access);

        assertThat(blacklist.recorded()).containsExactly(access);
        assertThat(sessionCount(accountId)).isZero();
    }

    @Test
    void duplicateConcurrentLogoutsAreBothSafeAndLeaveNoSession() throws Exception {
        UUID accountId = activeAccount();
        openSession(accountId);
        String access = accessToken(accountId);
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> logout = () -> {
                start.await(10, TimeUnit.SECONDS);
                authService.logout(accountId, access);
                return null;
            };
            Future<Void> first = pool.submit(logout);
            Future<Void> second = pool.submit(logout);
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(sessionCount(accountId)).isZero();
        assertThat(blacklist.recorded()).contains(access);
    }

    @Test
    void logoutWaitsForRotationRowLockThenDeletesTheRotatedSession() throws Exception {
        UUID accountId = activeAccount();
        String oldRefresh = openSession(accountId);
        String access = accessToken(accountId);
        String rotatedRefresh = tokenProvider.generateRefreshToken(accountId);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection rotation = dataSource.getConnection()) {
            rotation.setAutoCommit(false);
            // 회전이 행을 잠근 상태를 재현한다(refresh 회전의 findByRefreshTokenForUpdate 와 같은 잠금).
            try (PreparedStatement lock = rotation.prepareStatement(
                    "select refresh_token_id from " + IdentityDatabaseSchema.NAME
                            + ".refresh_token where account_id = ? for update")) {
                lock.setObject(1, accountId);
                try (ResultSet ignored = lock.executeQuery()) {
                    assertThat(ignored.next()).isTrue();
                }
            }

            Future<Void> logout = pool.submit(() -> {
                authService.logout(accountId, access);
                return null;
            });
            awaitLockWaiters(1);
            assertThat(logout.isDone()).isFalse();

            // 회전이 새 refresh 토큰으로 바꾸고 커밋한다. 로그아웃은 이 커밋을 기다렸다가 그 행을 지운다.
            try (PreparedStatement update = rotation.prepareStatement(
                    "update " + IdentityDatabaseSchema.NAME
                            + ".refresh_token set refresh_token = ? where account_id = ?")) {
                update.setString(1, rotatedRefresh);
                update.setObject(2, accountId);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            rotation.commit();

            logout.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(sessionCount(accountId)).isZero();
        assertThatThrownBy(() -> authService.refreshToken(oldRefresh)).isInstanceOf(TokenLifecycleException.class);
        assertThatThrownBy(() -> authService.refreshToken(rotatedRefresh)).isInstanceOf(TokenLifecycleException.class);
    }

    /**
     * 다른 연결이 세션 행을 지우고 커밋을 보류한다. 로그아웃은 잠금 대기에 들어간 뒤 커밋을 기다렸다가 성공해야 한다.
     * 고치기 전 코드(파생 삭제: SELECT 뒤 엔티티별 DELETE)에서는 커밋 뒤 DELETE 가 0행을 세서 StaleStateException 이 나고,
     * 로그아웃이 SESSION_REVOCATION 으로 실패해 차단이 호출되지 않는다. 이 시험은 그 실패를 잡는다.
     */
    @Test
    void logoutWaitsForAnotherConnectionsPendingDeleteAndStillSucceedsWithTokenBlacklisted() throws Exception {
        UUID accountId = activeAccount();
        openSession(accountId);
        String access = accessToken(accountId);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement delete = other.prepareStatement(
                    "delete from " + IdentityDatabaseSchema.NAME + ".refresh_token where account_id = ?")) {
                delete.setObject(1, accountId);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
            Future<Void> logout = pool.submit(() -> {
                authService.logout(accountId, access);
                return null;
            });
            awaitLockWaiters(1);
            assertThat(logout.isDone()).isFalse();

            other.commit();

            logout.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(blacklist.recorded()).containsExactly(access);
        assertThat(sessionCount(accountId)).isZero();
    }

    /**
     * 로그아웃 삭제가 커밋을 기다리는 동안 실제 refreshToken() 이 같은 행을 기다린다. 커밋 뒤에는 거부되고 세션이 생기지 않아야 한다.
     */
    @Test
    void refreshDuringPendingLogoutDeleteIsRejectedAndCreatesNoSession() throws Exception {
        UUID accountId = activeAccount();
        String oldRefresh = openSession(accountId);
        String access = accessToken(accountId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (PreparedStatement delete = other.prepareStatement(
                    "delete from " + IdentityDatabaseSchema.NAME + ".refresh_token where account_id = ?")) {
                delete.setObject(1, accountId);
                assertThat(delete.executeUpdate()).isEqualTo(1);
            }
            Future<Void> logout = pool.submit(() -> {
                authService.logout(accountId, access);
                return null;
            });
            Future<TokenLifecycleException> refresh = pool.submit(() -> {
                try {
                    authService.refreshToken(oldRefresh);
                    return null;
                } catch (TokenLifecycleException rejected) {
                    return rejected;
                }
            });
            awaitLockWaiters(2);

            other.commit();

            logout.get(30, TimeUnit.SECONDS);
            TokenLifecycleException rejected = refresh.get(30, TimeUnit.SECONDS);
            assertThat(rejected).isNotNull();
            assertThat(rejected.reason()).isEqualTo(TokenLifecycleException.Reason.REFRESH_TOKEN_NOT_FOUND);
        } finally {
            pool.shutdownNow();
        }

        assertThat(sessionCount(accountId)).isZero();
        assertThatThrownBy(() -> authService.refreshToken(oldRefresh)).isInstanceOf(TokenLifecycleException.class);
    }

    /**
     * 실제 프록시와 실제 DB 에서 세션 삭제가 실패하도록 트리거로 주입한다. 실패는 SESSION_REVOCATION 이고 차단은 호출되지 않는다.
     */
    @Test
    void databaseDeleteFailureIsSessionRevocationAndNeverBlacklists() throws Exception {
        UUID accountId = activeAccount();
        openSession(accountId);
        String access = accessToken(accountId);
        String suffix = accountId.toString().replace("-", "");
        String function = IdentityDatabaseSchema.NAME + ".test_fail_delete_" + suffix;
        String trigger = "test_fail_delete_trigger_" + suffix;
        execute("create function " + function + "() returns trigger language plpgsql as $$ begin "
                + "raise exception 'injected delete failure'; end $$");
        execute("create trigger " + trigger + " before delete on " + IdentityDatabaseSchema.NAME + ".refresh_token "
                + "for each row when (old.account_id = '" + accountId + "'::uuid) execute function " + function + "()");
        try {
            assertThatThrownBy(() -> authService.logout(accountId, access))
                    .isInstanceOfSatisfying(LogoutIncompleteException.class, error ->
                            assertThat(error.stage()).isEqualTo(LogoutIncompleteException.Stage.SESSION_REVOCATION));
            assertThat(blacklist.recorded()).isEmpty();
            assertThat(sessionCount(accountId)).isEqualTo(1);
        } finally {
            execute("drop trigger if exists " + trigger + " on " + IdentityDatabaseSchema.NAME + ".refresh_token");
            execute("drop function if exists " + function + "()");
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.execute();
        }
    }

    /** pg_stat_activity 에서 refresh_token 잠금 대기 세션이 expected 개 이상 생길 때까지 기다린다(고정 sleep 없음). */
    private void awaitLockWaiters(int expected) throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try (Connection observer = dataSource.getConnection();
             PreparedStatement waiting = observer.prepareStatement(
                     "select count(*) from pg_stat_activity where wait_event_type = 'Lock'"
                             + " and query ilike '%refresh_token%' and pid <> pg_backend_pid()")) {
            while (true) {
                try (ResultSet rs = waiting.executeQuery()) {
                    rs.next();
                    if (rs.getInt(1) >= expected) {
                        return;
                    }
                }
                if (System.nanoTime() > deadline) {
                    throw new AssertionError("expected " + expected + " lock waiter(s) on refresh_token");
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }
    }

    private UUID activeAccount() {
        return accounts.saveAndFlush(PlatformAccountEntity.create("logout-" + UUID.randomUUID() + "@example.com")).getId();
    }

    private String openSession(UUID accountId) {
        String refresh = tokenProvider.generateRefreshToken(accountId);
        tokenSession.replaceForAccount(accountId, refresh, OffsetDateTime.now().plusDays(7));
        return refresh;
    }

    private String accessToken(UUID accountId) {
        return tokenProvider.generateAccessToken(
                accountId, UUID.fromString(ORGANIZATION_ID), "MANAGER", UUID.fromString(PUBLIC_ID));
    }

    private int sessionCount(UUID accountId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "select count(*) from " + IdentityDatabaseSchema.NAME + ".refresh_token where account_id = ?")) {
            statement.setObject(1, accountId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("session count query failed", exception);
        }
    }

    /** 차단 포트 가짜. 쓰기 직전 관찰 훅과 실패 주입만 제공한다. */
    static final class RecordingBlacklist implements TokenBlacklistPort {

        private final List<String> recorded = new CopyOnWriteArrayList<>();
        private final AtomicInteger failures = new AtomicInteger();
        private volatile Runnable beforeWrite = () -> { };

        @Override
        public void addToBlacklist(String token, Duration ttl) {
            beforeWrite.run();
            if (failures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                throw new IllegalStateException("redis down");
            }
            recorded.add(token);
        }

        void failNext(int count) {
            failures.set(count);
        }

        void beforeWrite(Runnable hook) {
            beforeWrite = hook;
        }

        List<String> recorded() {
            return List.copyOf(recorded);
        }

        void reset() {
            recorded.clear();
            failures.set(0);
            beforeWrite = () -> { };
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({IdentityModuleConfiguration.class, LogoutRevocationTestConfiguration.class})
    static class TestApplication {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LogoutRevocationTestConfiguration {

        @Bean
        CRMIdentityProjectionPort crmIdentityProjectionPort() {
            return mock(CRMIdentityProjectionPort.class);
        }

        @Bean
        StringRedisTemplate stringRedisTemplate() {
            return mock(StringRedisTemplate.class);
        }

        @Bean
        @Primary
        RecordingBlacklist recordingBlacklist() {
            return new RecordingBlacklist();
        }
    }
}
