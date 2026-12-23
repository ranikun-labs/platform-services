package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.ConfirmResult;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 규칙: 표식(legacyUnverified)이 있는 이메일 잠금은 가입으로 넘겨받을 수 없다(RPL-562).
 * 조건식 의미를 실제 엔진(DynamoDB Local)으로 확인한다. 자격증명은 더미이고 실제 AWS에는 연결하지 않는다.
 */
class LegacyEmailLockGuardLocalTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final String IDENTITY = "identity-legacy-lock";
    private static final String STATUS = "status-legacy-lock";
    private static final long NOW = 1_800_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final EmailIndexKeyer KEYER = EmailIndexKeyer.PLAINTEXT_LEGACY;
    private static DynamoDbClient client;

    private final UUID owner = UUID.randomUUID();
    private final String email = "person-" + UUID.randomUUID() + "@gmail.com";

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(stringAttribute("pk"), stringAttribute("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(stringAttribute("accountId"))
                .keySchema(key("accountId", KeyType.HASH)));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    // ---- 표식이 있는 잠금: 두 경로 모두 인수 0 ---------------------------------------

    /** 만료 시각 없음(이전 도구가 쓰는 모양), 지난 만료 시각, 남은 만료 시각. */
    @ParameterizedTest
    @ValueSource(longs = {0, NOW - 1, NOW + 1_000})
    void emailSignupNeverTakesAMarkedLock(long pendingExpiresAt) {
        Map<String, AttributeValue> lock = putLock(true, pendingExpiresAt);
        UUID candidate = UUID.randomUUID();

        assertThat(register(candidate)).isInstanceOf(AccountRegistrationPort.DuplicateEmail.class);

        assertThat(lock()).isEqualTo(lock);
        assertNothingCreatedFor(candidate);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, NOW - 1, NOW + 1_000})
    void googleSignupNeverTakesAMarkedLockAndAnswersLikeAnyUsedEmail(long pendingExpiresAt) {
        Map<String, AttributeValue> lock = putLock(true, pendingExpiresAt);
        UUID candidate = UUID.randomUUID();

        assertThat(google(client, true, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);
        // 확인 화면이 떠 있는 동안 표식이 생긴 경우와 같다. 확인 단계도 스스로 거부한다.
        assertThat(confirmGoogle(client, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);

        assertThat(lock()).isEqualTo(lock);
        assertNothingCreatedFor(candidate);
    }

    @Test
    void googleAnswersLikeAnyUsedEmailForAMarkedLockEvenWhenSignupIsClosed() {
        putLock(true, 0);
        assertThat(google(client, false, UUID.randomUUID())).isInstanceOf(GoogleAccountPort.EmailInUse.class);
    }

    /** 표식을 인수 제한보다 먼저 본다. 원래 계정이 정지·회수됐어도 답은 이미 쓰는 이메일과 같다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMarkedLockAnswersEmailInUseEvenWhenItsAccountCouldNotBeTakenOver(boolean markedBeforeTheRead) {
        putInactiveAccount();
        client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(owner.toString())))
                .updateExpression("SET accountStatus = :s, devAiAccess = :d")
                .expressionAttributeValues(Map.of(":s", s("SUSPENDED"), ":d", s("REVOKED"))));
        putLock(markedBeforeTheRead, NOW - 1);
        UUID candidate = UUID.randomUUID();
        AtomicBoolean marked = new AtomicBoolean(markedBeforeTheRead);
        DynamoDbClient dynamo = beforeTransact(() -> {
            if (marked.compareAndSet(false, true)) {
                putLock(true, NOW - 1);
            }
        });

        assertThat(google(dynamo, true, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);
        assertThat(confirmGoogle(dynamo, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);

        assertThat(marked).isTrue();
        assertThat(lock().get("accountId").s()).isEqualTo(owner.toString());
        assertNothingCreatedFor(candidate);
    }

    @Test
    void googleWriteConditionHoldsWhenTheMarkerAppearsAfterTheRead() {
        putLock(false, NOW - 1);
        putInactiveAccount();
        UUID candidate = UUID.randomUUID();
        AtomicBoolean marked = new AtomicBoolean();
        // 가입이 잠금을 읽은 뒤, 쓰기 직전에 같은 소유자의 잠금에 표식이 생긴 상황이다.
        DynamoDbClient markBeforeWrite = beforeTransact(() -> {
            if (marked.compareAndSet(false, true)) {
                putLock(true, NOW - 1);
            }
        });

        assertThat(google(markBeforeWrite, true, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);

        assertThat(marked).isTrue();
        assertThat(lock().get("accountId").s()).isEqualTo(owner.toString());
        assertThat(lock()).containsKey("legacyUnverified").doesNotContainKey("verifiedAt");
        assertNothingCreatedFor(candidate);
    }

    @Test
    void concurrentEmailAndGoogleSignupsNeverTakeAMarkedLock() throws Exception {
        Map<String, AttributeValue> lock = putLock(true, NOW - 1);
        List<UUID> candidates = new ArrayList<>();
        List<Callable<Object>> calls = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            UUID byEmail = UUID.randomUUID();
            UUID byGoogle = UUID.randomUUID();
            candidates.add(byEmail);
            candidates.add(byGoogle);
            calls.add(() -> register(byEmail));
            calls.add(() -> google(client, true, byGoogle));
        }

        List<Object> results = runTogether(calls);

        // 저장소 경합 실패는 허용한다(아무것도 쓰지 않는다). 가입 성공은 한 건도 없어야 한다.
        assertThat(results).hasSize(16).allMatch(result -> result instanceof AccountRegistrationPort.DuplicateEmail
                || result instanceof GoogleAccountPort.EmailInUse || result instanceof AccountStatusStoreException);
        assertThat(lock()).isEqualTo(lock);
        candidates.forEach(LegacyEmailLockGuardLocalTest::assertNothingCreatedFor);
    }

    @Test
    void emailCodeDoesNotVerifyAMarkedLock() {
        Map<String, AttributeValue> lock = putLock(true, 0);
        putInactiveAccountWithCode();

        assertThat(confirm()).isEqualTo(ConfirmResult.REJECTED);

        assertThat(lock()).isEqualTo(lock);
        assertOwnerStaysInactiveWithoutAccess();
    }

    /** 코드 요청부터 확인까지 서비스 전체 흐름. 표식이 있으면 받은 코드가 맞아도 기존 거부 응답이고 계정은 그대로다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestAndConfirmActivateAnInactiveAccountOnlyWhenTheLockHasNoMarker(boolean marked) {
        Map<String, AttributeValue> lock = putLock(marked, 0);
        putInactiveAccount();
        String loginId = putLogin();
        List<String> codes = new ArrayList<>();
        DevAiEmailVerificationService service = verification(CLOCK, 10, codes);

        assertThat(service.request(loginId)).isEqualTo(DevAiEmailVerificationService.RequestResult.ACCEPTED);
        assertThat(codes).hasSize(1);
        var outcome = service.confirm(loginId, codes.get(0));

        if (marked) {
            assertThat(outcome).isEqualTo(DevAiEmailVerificationService.ConfirmOutcome.REJECTED);
            assertThat(lock()).isEqualTo(lock);
            assertOwnerStaysInactiveWithoutAccess();
        } else {
            assertThat(outcome).isEqualTo(DevAiEmailVerificationService.ConfirmOutcome.CONFIRMED);
            assertThat(status(owner).get("accountStatus").s()).isEqualTo("ACTIVE");
        }
    }

    /** 하루 발송 상한(RPL-450)과 잠금 보호를 함께 쓴다. 횟수 행은 잠금과 pk가 같지만 서로를 바꾸지 않는다. */
    @Test
    void theDailySendLimitAndTheMarkedLockHoldTogether() {
        Map<String, AttributeValue> lock = putLock(true, 0);
        putInactiveAccount();
        String loginId = putLogin();
        List<String> codes = new ArrayList<>();
        DevAiEmailVerificationService last = null;
        for (int i = 0; i < 4; i++) {
            last = verification(Clock.fixed(Instant.ofEpochSecond(NOW + 2 * i), ZoneOffset.UTC), 2, codes);
            assertThat(last.request(loginId)).isEqualTo(DevAiEmailVerificationService.RequestResult.ACCEPTED);
        }

        assertThat(codes).hasSize(2);
        assertThat(lock()).isEqualTo(lock);
        assertThat(last.confirm(loginId, codes.get(1))).isEqualTo(DevAiEmailVerificationService.ConfirmOutcome.REJECTED);
        UUID candidate = UUID.randomUUID();
        assertThat(register(candidate)).isInstanceOf(AccountRegistrationPort.DuplicateEmail.class);
        assertThat(google(client, true, candidate)).isInstanceOf(GoogleAccountPort.EmailInUse.class);
        assertNothingCreatedFor(candidate);
        assertThat(lock()).isEqualTo(lock);
        assertOwnerStaysInactiveWithoutAccess();
        assertThat(client.getItem(b -> b.tableName(IDENTITY).consistentRead(true).key(Map.of(
                "pk", s("EMAIL#" + KEYER.indexKey(email)), "sk", s("CODESENDS")))).item().get("attemptCount").n()).isEqualTo("2");
    }

    // ---- 표식이 없는 잠금: 기존 동작 그대로 -------------------------------------------

    @Test
    void emailSignupStillTakesAnExpiredUnmarkedLock() {
        putLock(false, NOW - 1);
        UUID candidate = UUID.randomUUID();
        assertThat(register(candidate)).isEqualTo(new AccountRegistrationPort.Registered(candidate));
        assertThat(lock().get("accountId").s()).isEqualTo(candidate.toString());
    }

    @Test
    void emailSignupStillRefusesAnUnexpiredUnmarkedLock() {
        putLock(false, NOW + 1_000);
        assertThat(register(UUID.randomUUID())).isInstanceOf(AccountRegistrationPort.DuplicateEmail.class);
        assertThat(lock().get("accountId").s()).isEqualTo(owner.toString());
    }

    @ParameterizedTest
    @ValueSource(longs = {NOW - 1, NOW + 1_000})
    void googleSignupStillTakesAnUnmarkedPendingLock(long pendingExpiresAt) {
        putLock(false, pendingExpiresAt);
        putInactiveAccount();
        UUID candidate = UUID.randomUUID();
        assertThat(google(client, true, candidate)).isEqualTo(new GoogleAccountPort.Created(candidate));
        assertThat(lock().get("accountId").s()).isEqualTo(candidate.toString());
        assertThat(lock()).containsKey("verifiedAt");
    }

    @Test
    void emailCodeStillVerifiesAnUnmarkedLock() {
        putLock(false, NOW + 1_000);
        putInactiveAccountWithCode();
        assertThat(confirm()).isEqualTo(ConfirmResult.CONFIRMED);
        assertThat(lock()).containsKey("verifiedAt");
        assertThat(status(owner).get("accountStatus").s()).isEqualTo("ACTIVE");
    }

    // ---- 도우미 ----------------------------------------------------------------------

    private AccountRegistrationPort.RegistrationResult register(UUID candidate) {
        return new DynamoAccountRegistrationAdapter(client, IDENTITY, STATUS, CLOCK, Duration.ofHours(24), 0, KEYER)
                .register(new NewPasswordAccount(candidate, email, "login-" + candidate, "$2a$10$hash",
                        new TermsConsent(Product.DEV_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, true, null, NOW)));
    }

    /** 첫 판정이 가입 가능이면 확인까지 마친다. 확인 단계만 볼 때는 {@link #confirmGoogle}을 쓴다. */
    private Object google(DynamoDbClient dynamo, boolean signupEnabled, UUID candidate) {
        GoogleAccountPort.Resolution first = googleAdapter(dynamo, signupEnabled).resolve("sub-" + candidate, email, true);
        return first instanceof GoogleAccountPort.SignupEligible ? confirmGoogle(dynamo, candidate) : first;
    }

    private GoogleAccountPort.Confirmation confirmGoogle(DynamoDbClient dynamo, UUID candidate) {
        return GoogleSignups.confirm(client, IDENTITY, STATUS, googleAdapter(dynamo, true), "sub-" + candidate, email, candidate, NOW);
    }

    private static DynamoGoogleAccountAdapter googleAdapter(DynamoDbClient dynamo, boolean signupEnabled) {
        return new DynamoGoogleAccountAdapter(dynamo, IDENTITY, STATUS, CLOCK, KEYER, 0, signupEnabled);
    }

    private String putLogin() {
        String loginId = "legacy." + owner.toString().substring(0, 8);
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER"),
                "accountId", s(owner.toString()))));
        return loginId;
    }

    private static DevAiEmailVerificationService verification(Clock clock, int dailyLimit, List<String> codes) {
        return new DevAiEmailVerificationService(
                new DynamoDevAiAccountDirectory(client, IDENTITY, KEYER),
                new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, clock),
                new DynamoEmailVerificationAdapter(client, IDENTITY, STATUS, clock, KEYER),
                new DynamoEmailSendQuota(client, IDENTITY, KEYER, clock, dailyLimit),
                (account, code) -> "hash-" + account + "-" + code,
                (to, code, ttlSeconds) -> codes.add(code),
                clock, new DevAiEmailVerificationService.Settings(600, 3, 1, 900),
                new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
    }

    private ConfirmResult confirm() {
        return new DynamoEmailVerificationAdapter(client, IDENTITY, STATUS, CLOCK, KEYER).confirm(owner, "code-hash", 3);
    }

    /** @param pendingExpiresAt 0이면 쓰지 않는다. */
    private Map<String, AttributeValue> putLock(boolean marked, long pendingExpiresAt) {
        Map<String, AttributeValue> lock = new HashMap<>(Map.of("pk", s("EMAIL#" + KEYER.indexKey(email)), "sk", s("OWNER"),
                "accountId", s(owner.toString()), "schemaVersion", n(1)));
        if (marked) {
            lock.put("legacyUnverified", AttributeValue.builder().bool(true).build());
        }
        if (pendingExpiresAt > 0) {
            lock.put("pendingExpiresAt", n(pendingExpiresAt));
        }
        client.putItem(b -> b.tableName(IDENTITY).item(lock));
        return lock;
    }

    private void assertOwnerStaysInactiveWithoutAccess() {
        assertThat(status(owner).get("accountStatus").s()).isEqualTo("INACTIVE");
        assertThat(status(owner).get("version").n()).isEqualTo("1");
        assertThat(status(owner)).doesNotContainKey("devAiAccess");
    }

    private void putInactiveAccountWithCode() {
        putInactiveAccount();
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", s("ACCT#" + owner), "sk", s("EMAILCODE"),
                "codeHash", s("code-hash"), "issuedAt", n(NOW), "expiresAt", n(NOW + 600), "attempts", n(1))));
    }

    private void putInactiveAccount() {
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", s("ACCT#" + owner), "sk", s("PROFILE"),
                "primaryEmail", s(email))));
        client.putItem(b -> b.tableName(STATUS).item(Map.of("accountId", s(owner.toString()),
                "accountStatus", s("INACTIVE"), "version", n(1), "updatedAt", n(NOW))));
    }

    private Map<String, AttributeValue> lock() {
        return client.getItem(b -> b.tableName(IDENTITY).consistentRead(true)
                .key(Map.of("pk", s("EMAIL#" + KEYER.indexKey(email)), "sk", s("OWNER")))).item();
    }

    private static Map<String, AttributeValue> status(UUID account) {
        return client.getItem(b -> b.tableName(STATUS).consistentRead(true)
                .key(Map.of("accountId", s(account.toString())))).item();
    }

    private static void assertNothingCreatedFor(UUID candidate) {
        assertThat(status(candidate)).isEmpty();
        for (String pk : List.of("ACCT#" + candidate, "LOGIN#login-" + candidate, "EXT#google#sub-" + candidate)) {
            assertThat(client.query(b -> b.tableName(IDENTITY).consistentRead(true).keyConditionExpression("pk = :pk")
                    .expressionAttributeValues(Map.of(":pk", s(pk)))).items()).isEmpty();
        }
    }

    private static DynamoDbClient beforeTransact(Runnable action) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems")) {
                        action.run();
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    /** 모든 호출을 같은 순간에 시작한다. 저장소 예외는 결과로 돌려준다. */
    private static List<Object> runTogether(List<Callable<Object>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return call.call();
                    } catch (AccountStatusStoreException contention) {
                        return contention;
                    }
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static AttributeDefinition stringAttribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
