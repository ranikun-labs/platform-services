package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 계정별 연속 로그인 실패 제한(RPL-446). 실제 저장소 동작을 흉내 내는 InMemoryDynamoDb로 시험한다. */
class DynamoCredentialLoginLockTest {

    private static final String IDENTITY = "identity";
    private static final String PASSWORD = "correct-horse-1";
    private static final long T0 = 1_800_000_000L;
    private static final long DAY = 86_400L;

    private final UUID account = UUID.randomUUID();
    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
    private final CountingEncoder encoder = new CountingEncoder(new BCryptPasswordEncoder(4));
    private final DynamoRefreshTokenAdapterTest.MutableClock clock =
            new DynamoRefreshTokenAdapterTest.MutableClock(Instant.ofEpochSecond(T0));
    private final DynamoCredentialAdapter adapter = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900,
            keys(SHARED_KEY));

    DynamoCredentialLoginLockTest() {
        db.putRaw(IDENTITY, Map.of("pk", s("LOGIN#alice"), "sk", s("OWNER"), "accountId", s(account.toString())));
        String hash = encoder.encode(PASSWORD);
        encoder.realHash = hash;
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"),
                "loginId", s("alice"), "passwordHash", s(hash)));
    }

    /** 아이디와 이메일 실패가 한 계정 카운터에 합쳐지고, 상한에서 멈춘다(RPL-673). 잠금 중에는 어느 쪽으로도 늘지 않는다. */
    @Test
    void idAndEmailFailuresShareOneCounterAndStopAtTen() {
        var keyer = new com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer(keys(SHARED_KEY));
        var withEmail = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900, keys(SHARED_KEY), keyer);
        db.putRaw(IDENTITY, Map.of("pk", s("EMAIL#" + keyer.indexKey("alice@example.com")), "sk", s("OWNER"),
                "accountId", s(account.toString()), "verifiedAt", AttributeValue.builder().n(Long.toString(T0)).build()));
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("PROFILE"), "primaryEmail", s("alice@example.com")));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> withEmail.verify("alice", "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> withEmail.verifyEmail("alice@example.com", "wrong-password-1"))
                    .isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        assertThat(failureCount()).isEqualTo("10");
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> withEmail.verify("alice", "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> withEmail.verifyEmail("alice@example.com", "wrong-password-1"))
                    .isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        assertThat(failureCount()).as("잠금 중에는 어느 경로로도 늘지 않는다").isEqualTo("10");
    }

    @Test
    void correctLoginResetsTheConsecutiveFailureCount() {
        wrongTimes(9);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
        wrongTimes(9);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    @Test
    void theTenthConsecutiveWrongPasswordLocksAndTheRightPasswordIsRefused() {
        wrongTimes(10);
        assertThat(failureCount()).isEqualTo("10");
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void lockEndsExactlyNineHundredSecondsAfterTheLimitIsReached() {
        wrongTimes(10); // 상한에 닿은 시각 T0 → 잠금 해제 T0+900
        clock.now = Instant.ofEpochSecond(T0 + 899);
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    @Test
    void wrongAndRightPasswordsGiveTheSameOutcomeWhileLocked() {
        wrongTimes(10);
        assertThatThrownBy(() -> adapter.authenticate("alice", "wrong-password"))
                .isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD))
                .isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void lockedAttemptRunsBcryptExactlyOnceLikeAWrongPassword() {
        wrongTimes(10);
        int before = encoder.matchCalls.get();
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThat(encoder.matchCalls.get() - before).as("잠금 중 bcrypt는 정확히 1회").isEqualTo(1);
    }

    @Test
    void failuresWhileLockedDoNotExtendTheLock() {
        wrongTimes(10); // 잠금 해제 T0+900
        clock.now = Instant.ofEpochSecond(T0 + 500);
        wrongTimes(3);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    @Test
    void afterTheLockEndsTheCountStartsAgainFromOne() {
        wrongTimes(10);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        wrongTimes(1);
        assertThat(failureCount()).isEqualTo("1");
        wrongTimes(8); // 연속 9회: 아직 잠기지 않는다
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    @Test
    void lockRowTtlOutlivesTheLockByOneDay() {
        wrongTimes(10);
        assertThat(db.item(IDENTITY, counterKey()).get("ttl").n()).isEqualTo(Long.toString(T0 + 900 + DAY));
    }

    @Test
    void concurrentWrongPasswordsReachBcryptAtMostTheLimit() throws Exception {
        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> outcomes = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            outcomes.add(pool.submit(() -> {
                start.await();
                try {
                    adapter.authenticate("alice", "wrong-password");
                    return "ok";
                } catch (InvalidCredentialsException denied) {
                    return "401";
                } catch (AccountStatusStoreException conflicted) {
                    return "503";
                }
            }));
        }
        start.countDown();
        for (Future<String> outcome : outcomes) {
            assertThat(outcome.get(60, TimeUnit.SECONDS)).isIn("401", "503");
        }
        pool.shutdown();
        int realComparisons = encoder.realMatchCalls.get();
        // 잠기기 전에 bcrypt까지 간 시도는 한도(10)를 넘지 못한다. 실패 기록은 그 시도 수와 같다.
        assertThat(realComparisons).as("bcrypt까지 간 동시 시도 수").isLessThanOrEqualTo(10).isGreaterThanOrEqualTo(1);
        assertThat(failureCount()).isEqualTo(Integer.toString(realComparisons));
    }

    @Test
    void conflictingReservationsRetryUpToFiveTimesBeforeBcryptAndThenSucceed() {
        ConflictingDynamo flaky = new ConflictingDynamo(db, 4);
        DynamoCredentialAdapter retrying = new DynamoCredentialAdapter(flaky, IDENTITY, encoder, clock, 10, 900, keys(SHARED_KEY));
        assertThat(retrying.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
        // 충돌 4회 + 성공한 예약 1회 + 성공 뒤 초기화 1회
        assertThat(flaky.updateCalls).isEqualTo(6);
    }

    @Test
    void fiveConflictsFailClosedWithoutAnyBcryptCall() {
        ConflictingDynamo flaky = new ConflictingDynamo(db, 5);
        DynamoCredentialAdapter failing = new DynamoCredentialAdapter(flaky, IDENTITY, encoder, clock, 10, 900, keys(SHARED_KEY));
        int before = encoder.matchCalls.get();
        assertThatThrownBy(() -> failing.authenticate("alice", PASSWORD)).isInstanceOf(AccountStatusStoreException.class);
        assertThat(encoder.matchCalls.get() - before).as("예약 없이 bcrypt 없음").isZero();
        assertThat(flaky.updateCalls).isEqualTo(5);
        // 기록되지 않았으므로 카운터도 늘지 않았다(우회 없음).
        assertThat(db.item(IDENTITY, counterKey())).isNullOrEmpty();
    }

    @Test
    void guessingAnUnknownLoginIdLocksOnlyItsOwnAnonymousCounter() {
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> adapter.authenticate("ghost-user", "wrong-password"))
                    .isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    @Test
    void twoInstancesWithTheSameKeyShareTheCounterForAnUnknownLoginId() {
        ConflictingDynamo first = new ConflictingDynamo(db, 0);
        ConflictingDynamo second = new ConflictingDynamo(db, 0);
        DynamoCredentialAdapter a = new DynamoCredentialAdapter(first, IDENTITY, encoder, clock, 10, 900, keys(SHARED_KEY));
        DynamoCredentialAdapter b = new DynamoCredentialAdapter(second, IDENTITY, encoder, clock, 10, 900, keys(SHARED_KEY));
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> a.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> b.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        // 두 인스턴스가 합쳐 10회 실패했으므로 이후 시도는 어느 인스턴스에서도 예약되지 않는다(쓰기 0회).
        int writesBefore = first.writesOk + second.writesOk;
        assertThatThrownBy(() -> a.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> b.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThat(first.writesOk + second.writesOk - writesBefore).as("공유 잠금이면 쓰기 없이 거부").isZero();
    }

    @Test
    void anUnknownLoginIdAndAnExistingAccountShowTheSameStormInvariants() throws Exception {
        StormResult unknown = storm("ghost-user", false);
        StormResult existing = storm("alice", true);
        for (StormResult r : List.of(unknown, existing)) {
            assertThat(r.allowedWrites).as("잠기기 전 예약은 한도 이하").isLessThanOrEqualTo(10);
            assertThat(r.bcryptCalls).as("503 아닌 응답마다 bcrypt 1회").isEqualTo(r.unauthorized + r.ok);
            assertThat(r.unauthorized + r.unavailable).isEqualTo(30);
        }
        // 경쟁 결과의 정확한 개수는 실행마다 달라질 수 있어 같음(equality)은 단언하지 않는다. 불변식만 확인한다.
    }

    private record StormResult(int allowedWrites, int bcryptCalls, int unauthorized, int unavailable, int ok) {
    }

    /** 같은 조건의 동시 실패 요청 30개. 새 DB에서 돌린다. */
    private StormResult storm(String loginId, boolean seedAccount) throws Exception {
        InMemoryDynamoDb fresh = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
        if (seedAccount) {
            fresh.putRaw(IDENTITY, Map.of("pk", s("LOGIN#alice"), "sk", s("OWNER"), "accountId", s(account.toString())));
            fresh.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"),
                    "loginId", s("alice"), "passwordHash", s(encoder.encode(PASSWORD))));
        }
        ConflictingDynamo counting = new ConflictingDynamo(fresh, 0);
        CountingEncoder local = new CountingEncoder(new BCryptPasswordEncoder(4));
        DynamoCredentialAdapter storm = new DynamoCredentialAdapter(counting, IDENTITY, local, clock, 10, 900, keys(SHARED_KEY));
        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> outcomes = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            outcomes.add(pool.submit(() -> {
                start.await();
                try {
                    storm.authenticate(loginId, "wrong-password");
                    return "ok";
                } catch (InvalidCredentialsException denied) {
                    return "401";
                } catch (AccountStatusStoreException conflicted) {
                    return "503";
                }
            }));
        }
        start.countDown();
        int ok = 0;
        int unauthorized = 0;
        int unavailable = 0;
        for (Future<String> outcome : outcomes) {
            String value = outcome.get(60, TimeUnit.SECONDS);
            switch (value) {
                case "ok" -> ok++;
                case "401" -> unauthorized++;
                default -> unavailable++;
            }
        }
        pool.shutdown();
        return new StormResult(counting.writesOk, local.matchCalls.get(), unauthorized, unavailable, ok);
    }

    @Test
    void nullAnonymousKeySourceIsRefused() {
        assertThatThrownBy(() -> new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void aKeyLoadFailureGivesTheSameFailureForAnExistingAndAnUnknownLogin() {
        CountingKeys keys = new CountingKeys();
        keys.fail = true;
        DynamoCredentialAdapter broken = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900, keys);
        // 있는 계정과 없는 ID 모두 저장소 장애(503 경로)와 같은 예외여야 한다. 한쪽만 401이면 계정 존재가 드러난다.
        assertThatThrownBy(() -> broken.authenticate("alice", "wrong-password")).isExactlyInstanceOf(AccountStatusStoreException.class);
        assertThatThrownBy(() -> broken.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(AccountStatusStoreException.class);
        assertThatThrownBy(() -> broken.authenticate("alice", PASSWORD)).isExactlyInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void theCounterKeyIsReadExactlyOnceOnEveryPathSoFirstLoadCostDoesNotRevealAnAccount() {
        CountingKeys keys = new CountingKeys();
        DynamoCredentialAdapter counted = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900, keys);
        assertThat(keys.calls.get()).as("없는 ID").isEqualTo(0);
        assertThatThrownBy(() -> counted.authenticate("ghost-user", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThat(keys.calls.get()).as("없는 ID 실패 1회").isEqualTo(1);
        assertThatThrownBy(() -> counted.authenticate("alice", "wrong-password")).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThat(keys.calls.get()).as("있는 계정 실패 1회 추가").isEqualTo(2);
        assertThat(counted.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
        assertThat(keys.calls.get()).as("있는 계정 성공 1회 추가").isEqualTo(3);
    }

    /** 키 공급자. fail이면 값을 읽을 때 실패하고, 호출 수를 센다. */
    static final class CountingKeys implements EmailIndexKeyProvider {
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean fail;

        @Override
        public String keyId() {
            return "k1";
        }

        @Override
        public byte[] hmacKey() {
            calls.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("secret could not be loaded");
            }
            return SHARED_KEY.clone();
        }
    }

    private void wrongTimes(int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> adapter.authenticate("alice", "wrong-password"))
                    .isExactlyInstanceOf(InvalidCredentialsException.class);
        }
    }

    private Map<String, AttributeValue> counterKey() {
        return Map.of("pk", s("ACCT#" + account), "sk", s("LOGINFAIL"));
    }

    private String failureCount() {
        return db.item(IDENTITY, counterKey()).get("failCount").n();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    /** 이메일 인덱스 HMAC 키 자리. 인스턴스들이 같은 값을 받아야 없는 ID 카운터 행이 같다. */
    static final byte[] SHARED_KEY = new byte[32];

    static {
        java.util.Arrays.fill(SHARED_KEY, (byte) 42);
    }

    static EmailIndexKeyProvider keys(byte[] key) {
        return new EmailIndexKeyProvider() {
            @Override
            public String keyId() {
                return "k1";
            }

            @Override
            public byte[] hmacKey() {
                return key.clone();
            }
        };
    }

    /** matches 호출을 센다. 실제 자격증명과 비교한 호출은 따로 센다(더미 비교와 구분). */
    static final class CountingEncoder implements PasswordEncoder {
        private final PasswordEncoder delegate;
        final AtomicInteger matchCalls = new AtomicInteger();
        final AtomicInteger realMatchCalls = new AtomicInteger();
        volatile String realHash;

        CountingEncoder(PasswordEncoder delegate) {
            this.delegate = delegate;
        }

        @Override
        public String encode(CharSequence raw) {
            return delegate.encode(raw);
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            matchCalls.incrementAndGet();
            if (encoded.equals(realHash)) {
                realMatchCalls.incrementAndGet();
            }
            return delegate.matches(raw, encoded);
        }
    }

    /** 처음 n번의 갱신을 조건 충돌로 실패시키는 저장소. 나머지는 실제 저장소로 보낸다. */
    static final class ConflictingDynamo implements DynamoDbClient {
        private final InMemoryDynamoDb db;
        private int conflictsLeft;
        int updateCalls;
        int writesOk;

        ConflictingDynamo(InMemoryDynamoDb db, int conflicts) {
            this.db = db;
            this.conflictsLeft = conflicts;
        }

        @Override
        public String serviceName() {
            return "conflicting-test";
        }

        @Override
        public void close() {
        }

        @Override
        public GetItemResponse getItem(GetItemRequest request) {
            return db.getItem(request);
        }

        @Override
        public UpdateItemResponse updateItem(UpdateItemRequest request) {
            updateCalls++;
            if (conflictsLeft > 0) {
                conflictsLeft--;
                throw ConditionalCheckFailedException.builder().message("conflict").build();
            }
            UpdateItemResponse ok = db.updateItem(request);
            writesOk++;
            return ok;
        }
    }
}
