package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 이메일 로그인 검증(RPL-673, {@link DynamoCredentialAdapter#verifyEmail}). 실패는 모두 같은 예외이고 bcrypt는 매번 1회다.
 * 아이디 로그인과 실패 카운터를 같은 계정 행으로 합치는지도 본다.
 */
class DynamoCredentialEmailLoginTest {

    private static final String IDENTITY = "identity";
    private static final String EMAIL = "alice@example.com";
    private static final String PASSWORD = "correct-horse-1";
    private static final long T0 = 1_800_000_000L;

    private final UUID account = UUID.randomUUID();
    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
    private final DynamoCredentialLoginLockTest.CountingEncoder encoder =
            new DynamoCredentialLoginLockTest.CountingEncoder(new BCryptPasswordEncoder(4));
    private final DynamoRefreshTokenAdapterTest.MutableClock clock =
            new DynamoRefreshTokenAdapterTest.MutableClock(Instant.ofEpochSecond(T0));
    private final HmacEmailIndexKeyer keyer = new HmacEmailIndexKeyer(DynamoCredentialLoginLockTest.keys(DynamoCredentialLoginLockTest.SHARED_KEY));
    private final DynamoCredentialAdapter adapter = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900,
            DynamoCredentialLoginLockTest.keys(DynamoCredentialLoginLockTest.SHARED_KEY), keyer);

    DynamoCredentialEmailLoginTest() {
        encoder.realHash = encoder.encode(PASSWORD);
        db.putRaw(IDENTITY, Map.of("pk", s("LOGIN#alice"), "sk", s("OWNER"), "accountId", s(account.toString())));
        putCredential(true);
        putOwner(true, account);
        putProfile(EMAIL);
    }

    /** 정상: 인증된 소유 행, 계정의 현재 이메일 일치, 비밀번호 행이 있을 때만 통과한다. */
    @Test
    void verifiedOwnerWithMatchingEmailAndPasswordLogsIn() {
        assertThat(adapter.verifyEmail(EMAIL, PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
    }

    /** 1. 이메일 입력이 소유 행과 계정 조회로 같은 계정에 닿는다. 아이디가 아니라 계정 ID 기준으로 비교한다. */
    @Test
    void emailResolvesThroughTheOwnerRowToTheAccountCredential() {
        AuthenticatedIdentity identity = adapter.verifyEmail(EMAIL, PASSWORD);
        assertThat(identity.accountId()).isEqualTo(account);
    }

    /** 3a. 인증 전 소유 행(verifiedAt 없음)은 맞는 비밀번호여도 거부한다. */
    @Test
    void ownerRowWithoutVerifiedAtIsRefusedEvenWithTheRightPassword() {
        db.putRaw(IDENTITY, Map.of("pk", s("EMAIL#" + keyer.indexKey(EMAIL)), "sk", s("OWNER"), "accountId", s(account.toString())));
        assertRefused(EMAIL, PASSWORD);
    }

    /** 3b. 계정의 현재 이메일과 소유 행이 다르면 거부한다(재설정과 같은 기준). */
    @Test
    void ownerRowThatDoesNotMatchTheAccountCurrentEmailIsRefused() {
        putProfile("other@example.com");
        assertRefused(EMAIL, PASSWORD);
    }

    /** 3c. 비밀번호 행이 없는 계정(Google로만 가입)은 같은 이메일이어도 거부한다. */
    @Test
    void accountWithoutPasswordCredentialIsRefused() {
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"), "loginId", s("alice")));
        assertRefused(EMAIL, PASSWORD);
    }

    /** 2. 조건을 다 만족하지 않은 이메일은 계정 카운터를 쓰지 않는다(이메일별 익명 카운터를 쓴다). */
    @Test
    void emailWithMismatchedProfileDoesNotCountAgainstTheAccount() {
        putProfile("other@example.com");
        assertNoAccountCounterAfterWrongPasswords();
    }

    @Test
    void unverifiedOwnerDoesNotCountAgainstTheAccount() {
        putOwner(false, account);
        assertNoAccountCounterAfterWrongPasswords();
    }

    @Test
    void googleOnlyAccountWithoutPasswordDoesNotCountAgainstTheAccount() {
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"), "loginId", s("alice")));
        assertNoAccountCounterAfterWrongPasswords();
    }

    private void assertNoAccountCounterAfterWrongPasswords() {
        for (int i = 0; i < 3; i++) {
            assertRefused(EMAIL, "wrong-password-1");
        }
        assertThat(db.getItem(GetItemRequest.builder().tableName(IDENTITY)
                .key(Map.of("pk", s("ACCT#" + account), "sk", s("LOGINFAIL"))).build()).item())
                .as("조건을 만족하지 않은 이메일은 계정 카운터를 만들지 않는다").isEmpty();
    }

    /** 4. 없는 이메일, 틀린 비밀번호, 인증 전 소유 행은 같은 예외이고, bcrypt는 각각 정확히 1회다. */
    @Test
    void unknownEmailAndWrongPasswordGiveTheSameFailureWithOneBcryptEach() {
        assertRefusedOnceByBcrypt("nobody@example.com", PASSWORD);
        assertRefusedOnceByBcrypt(EMAIL, "wrong-password-1");
        db.putRaw(IDENTITY, Map.of("pk", s("EMAIL#" + keyer.indexKey("pending@example.com")), "sk", s("OWNER"),
                "accountId", s(account.toString())));
        assertRefusedOnceByBcrypt("pending@example.com", PASSWORD);
    }

    /** 4. 찾지 못한 이메일도 찾은 이메일과 같은 횟수의 저장소 읽기를 한다(예외 종류는 같다). */
    @Test
    void unknownEmailReadsTheSameNumberOfRowsAsAKnownOne() {
        int[] reads = {0};
        DynamoCredentialAdapter counted = new DynamoCredentialAdapter(countingReads(reads), IDENTITY, encoder, clock, 10, 900,
                DynamoCredentialLoginLockTest.keys(DynamoCredentialLoginLockTest.SHARED_KEY), keyer);
        assertThatThrownBy(() -> counted.verifyEmail("nobody@example.com", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
        int unknown = reads[0];
        reads[0] = 0;
        assertThatThrownBy(() -> counted.verifyEmail(EMAIL, "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThat(unknown).as("읽기 횟수: 찾지 못한 경우와 찾은 경우가 같아야 한다").isEqualTo(reads[0]);
    }

    /** GetItem 호출 수를 세는 얇은 위임. 저장소 동작은 그대로 InMemoryDynamoDb가 한다. */
    private DynamoDbClient countingReads(int[] reads) {
        return (DynamoDbClient) java.lang.reflect.Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getItem")) {
                        reads[0]++;
                    }
                    try {
                        return method.invoke(db, args);
                    } catch (java.lang.reflect.InvocationTargetException wrapped) {
                        throw wrapped.getCause();
                    }
                });
    }

    /** 5. 아이디와 이메일 실패가 같은 계정 카운터에 쌓이고 번갈아 써도 상한을 넘지 못한다. */
    @Test
    void idAndEmailFailuresShareOneAccountCounterAndLockTogether() {
        DynamoCredentialAdapter idAdapter = adapter;
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> idAdapter.verify("alice", "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> adapter.verifyEmail(EMAIL, "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        assertThat(failureCount()).as("이메일과 아이디 실패가 합쳐져 10회").isEqualTo("10");
        assertRefused(EMAIL, PASSWORD);
        assertThatThrownBy(() -> idAdapter.verify("alice", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    /** 5. 아이디와 이메일 실패가 동시에 섞여 들어와도 한 계정의 횟수로 세고, 비교까지 간 시도는 상한을 넘지 않는다. */
    @Test
    void simultaneousIdAndEmailFailuresAreCountedOnOneAccount() throws Exception {
        int threads = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> outcomes = new ArrayList<>();
        int before = encoder.realMatchCalls.get();
        for (int i = 0; i < threads; i++) {
            boolean byEmail = i % 2 == 0;
            outcomes.add(pool.submit(() -> {
                start.await();
                try {
                    if (byEmail) {
                        adapter.verifyEmail(EMAIL, "wrong-password-1");
                    } else {
                        adapter.verify("alice", "wrong-password-1");
                    }
                    return "ok";
                } catch (InvalidCredentialsException refused) {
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
        int compared = encoder.realMatchCalls.get() - before;
        assertThat(compared).isBetween(1, 10);
        assertThat(failureCount()).isEqualTo(Integer.toString(compared));

        // 남은 횟수를 두 방식으로 번갈아 채우면 두 방식이 함께 잠긴다.
        for (int i = compared; i < 10; i++) {
            if (i % 2 == 0) {
                assertRefused(EMAIL, "wrong-password-1");
            } else {
                assertThatThrownBy(() -> adapter.verify("alice", "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
            }
        }
        assertThat(failureCount()).isEqualTo("10");
        assertRefused(EMAIL, PASSWORD);
        assertThatThrownBy(() -> adapter.verify("alice", PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    /** 5. 잠금 중에도 이메일 시도는 bcrypt를 정확히 1회 돌린다(아이디 잠금과 같은 비용). */
    @Test
    void lockedEmailAttemptRunsBcryptOnceLikeAWrongPassword() {
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> adapter.verifyEmail(EMAIL, "wrong-password-1")).isExactlyInstanceOf(InvalidCredentialsException.class);
        }
        int before = encoder.matchCalls.get();
        assertRefused(EMAIL, PASSWORD);
        assertThat(encoder.matchCalls.get() - before).as("잠금 중 bcrypt는 정확히 1회").isEqualTo(1);
    }

    /** 6. 이 경로는 예외 메시지에 이메일·비밀번호를 싣지 않는다. */
    @Test
    void refusalMessageNeverContainsTheEmailOrPassword() {
        try {
            adapter.verifyEmail("nobody@example.com", "wrong-password-1");
            throw new AssertionError("must refuse");
        } catch (InvalidCredentialsException refused) {
            assertThat(String.valueOf(refused.getMessage())).doesNotContain("nobody@example.com", "wrong-password-1");
        }
    }

    /** 7. 같은 이메일이어도 Google로만 가입한 계정과 잇지 않는다. 비밀번호 행이 없으면 거부한다(3c와 같은 근거). */
    @Test
    void sameEmailDoesNotLinkToAGoogleOnlyAccount() {
        UUID google = UUID.randomUUID();
        db.putRaw(IDENTITY, Map.of("pk", s("EMAIL#" + keyer.indexKey("google@example.com")), "sk", s("OWNER"),
                "accountId", s(google.toString()), "verifiedAt", n(T0)));
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + google), "sk", s("PROFILE"), "primaryEmail", s("google@example.com")));
        assertRefused("google@example.com", PASSWORD);
    }

    /** 이메일 기능이 연결되지 않은 어댑터는 모든 이메일 입력을 거부한다(fail closed). */
    @Test
    void adapterWithoutEmailIndexRefusesEveryEmailAttempt() {
        DynamoCredentialAdapter unwired = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900,
                DynamoCredentialLoginLockTest.keys(DynamoCredentialLoginLockTest.SHARED_KEY));
        assertThatThrownBy(() -> unwired.verifyEmail(EMAIL, PASSWORD)).isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    /** 정규화는 가입·재설정이 쓰는 DevAiEmail 함수를 그대로 따른다. 대문자 입력도 같은 계정이다. */
    @Test
    void normalizedEmailFromTheSharedNormalizerFindsTheSameOwner() {
        String normalized = DevAiEmail.normalize("  Alice@Example.COM ").orElseThrow();
        assertThat(adapter.verifyEmail(normalized, PASSWORD).accountId()).isEqualTo(account);
    }

    private void assertRefused(String email, String password) {
        assertThatThrownBy(() -> adapter.verifyEmail(email, password)).isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    private void assertRefusedOnceByBcrypt(String email, String password) {
        int before = encoder.matchCalls.get();
        assertRefused(email, password);
        assertThat(encoder.matchCalls.get() - before).as("bcrypt 1회: " + email.hashCode()).isEqualTo(1);
    }

    private void putCredential(boolean withPassword) {
        if (withPassword) {
            db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"),
                    "loginId", s("alice"), "passwordHash", s(encoder.realHash)));
        }
    }

    private void putOwner(boolean verified, UUID owner) {
        Map<String, AttributeValue> row = new java.util.HashMap<>(Map.of(
                "pk", s("EMAIL#" + keyer.indexKey(EMAIL)), "sk", s("OWNER"), "accountId", s(owner.toString())));
        if (verified) {
            row.put("verifiedAt", n(T0));
        }
        db.putRaw(IDENTITY, row);
    }

    private void putProfile(String primaryEmail) {
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("PROFILE"), "primaryEmail", s(primaryEmail)));
    }

    private String failureCount() {
        return db.getItem(GetItemRequest.builder().tableName(IDENTITY)
                .key(Map.of("pk", s("ACCT#" + account), "sk", s("LOGINFAIL"))).build()).item().get("failCount").n();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
