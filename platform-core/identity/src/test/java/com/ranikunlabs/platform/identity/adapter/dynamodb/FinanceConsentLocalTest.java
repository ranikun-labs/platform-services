package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.FinanceConsentException;
import com.ranikunlabs.platform.identity.application.FinanceConsentException.Reason;
import com.ranikunlabs.platform.identity.application.FinanceReferenceAccessService;
import com.ranikunlabs.platform.identity.application.FinanceTerms;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.IssuedFinanceReferenceAccessToken;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 규칙(인증 계약 부록 R.5): Finance 토큰에는 ACTIVE, GRANTED, 유효한 Finance 동의가 모두 필요하고, 동의는 자격을 만들지 않는다.
 * 실제 엔진(DynamoDB Local)과 Identity 역할의 동작만으로 확인하고, 경쟁은 순서를 고정해 재현한다. 합성 데이터만 쓴다.
 */
class FinanceConsentLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final String PASSWORD = "Synthetic-Pass123";
    private static final String WRONG = "Wrong-Pass456";
    private static final long NOW = Instant.parse("2026-06-01T00:00:00Z").getEpochSecond();
    /** 한국 시간 2026-07-01 0시에 재동의가 필요한 새 약관이 시행된다. */
    private static final long NEXT_TERMS = Instant.parse("2026-06-30T15:00:00Z").getEpochSecond();
    private static final TermsCatalog TERMS =
            TermsCatalog.parse("1.0|2026-01-01|reagree;1.1|2026-03-01|notice;2.0|2026-07-01|reagree", "p1");
    private static final int LOGIN_LIMIT = 3;
    private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4);
    private static final String HASH = ENCODER.encode(PASSWORD);
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private final UUID account = UUID.randomUUID();
    private final String login = "person-" + account + "@example.test";
    private final AtomicInteger issued = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private volatile long now = NOW;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(now);
        }
    };
    private Runnable afterAdmissionRead = () -> { };
    private Runnable beforeWrite = () -> { };
    private Runnable afterWrite = () -> { };
    private boolean consentReadsFail;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder().endpointOverride(URI.create("http://localhost:" + port)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("pk"), attribute("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("accountId")).keySchema(key("accountId", KeyType.HASH)));
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    @BeforeEach
    void seed() {
        put(IDENTITY, Map.of("pk", s("LOGIN#" + login), "sk", s("OWNER"), "accountId", s(account.toString())));
        put(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"), "loginId", s(login),
                "passwordHash", s(HASH), "credentialRevision", n(1)));
        setStatus("ACTIVE");
        setEntitlement("GRANTED");
    }

    // ---- 로그인 판정 ------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"", "1.0|2099-01-01|reagree"})
    void withoutTermsInEffectEveryoneGetsTheSameAnswerAndNoAttemptIsUsed(String terms) {
        TermsCatalog closed = terms.isEmpty() ? TermsCatalog.EMPTY : TermsCatalog.parse(terms, "p1");
        for (String who : List.of(login, "nobody@example.test")) {
            for (String password : List.of(PASSWORD, WRONG)) {
                assertRefused(catchThrowable(() -> service(closed).authenticate(who, password)), Reason.TERMS_UNAVAILABLE, null);
                assertRefused(catchThrowable(() -> service(closed).agreeAndAuthenticate(who, password, false, "x")),
                        Reason.TERMS_UNAVAILABLE, null);
            }
        }
        assertThat(reads).as("계정을 조회하지 않는다").hasValue(0);
        assertThat(row("LOGINFAIL")).isEmpty();
        assertThat(issued).hasValue(0);
    }

    @Test
    void onlyAConsentMissingIsToldAndADevAiConsentDoesNotCount() {
        put(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#1.1"), "agreedAt", n(NOW)));

        assertRefused(catchThrowable(() -> service().authenticate(login, PASSWORD)), Reason.CONSENT_REQUIRED, "1.1");

        assertThat(issued).hasValue(0);
    }

    @Test
    void everyOtherRefusalLooksTheSameAndReadsAsMuch() {
        List<Integer> counts = new ArrayList<>();
        counts.add(readsOfRejected(login, WRONG));
        counts.add(readsOfRejected("nobody@example.test", PASSWORD));
        setEntitlement("REVOKED");
        counts.add(readsOfRejected(login, PASSWORD));
        setEntitlement("GRANTED");
        setStatus("SUSPENDED");
        counts.add(readsOfRejected(login, PASSWORD));

        assertThat(counts).containsOnly(counts.get(0));
        assertThat(issued).hasValue(0);
    }

    @Test
    void anUnreadableConsentFailsClosedWhetherOrNotThePasswordIsRight() {
        consentReadsFail = true;

        for (String password : List.of(PASSWORD, WRONG)) {
            assertThatThrownBy(() -> service().authenticate(login, password)).isInstanceOf(AccountStatusStoreException.class);
        }
        assertThat(issued).hasValue(0);
    }

    @Test
    void aTermsChangeWithoutReagreementAsksNothing() {
        putConsent("1.0", 1);
        assertThat(service().authenticate(login, PASSWORD)).isNotNull();

        now = NEXT_TERMS;
        assertRefused(catchThrowable(() -> service().authenticate(login, PASSWORD)), Reason.CONSENT_REQUIRED, "2.0");
    }

    /** 동의를 미룬 사람의 시도는 실패로 세지 않는다. 같은 횟수를 쓰는 다른 제품의 로그인이 잠기지 않는다. */
    @Test
    void postponingTheConsentNeverLocksTheAccount() {
        for (int i = 0; i < LOGIN_LIMIT + 2; i++) {
            assertRefused(catchThrowable(() -> service().authenticate(login, PASSWORD)), Reason.CONSENT_REQUIRED, "1.1");
        }
        assertThat(credentials().authenticate(login, PASSWORD).accountId()).isEqualTo(account);
    }

    // ---- 동의 받기 --------------------------------------------------------------------

    @Test
    void agreeingRecordsOneConsentAndSignsInWithoutTouchingAnythingElse() {
        put(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#1.0"), "agreedAt", n(1)));
        List<Map<String, AttributeValue>> before = accountRows();
        Map<String, AttributeValue> statusBefore = status();

        assertThat(service().agreeAndAuthenticate(login, PASSWORD, true, "1.1")).isNotNull();

        assertThat(consent("1.1")).isEqualTo(Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#FINANCE_HARNESS#1.1"),
                "agreedAt", n(NOW), "privacyNoticeVersion", s("p1"), "channel", s("email")));
        assertThat(accountRows()).hasSize(before.size() + 1).containsAll(before);
        assertThat(status()).isEqualTo(statusBefore);
        assertThat(service().authenticate(login, PASSWORD)).as("다시 묻지 않는다").isNotNull();
    }

    @Test
    void theAgreementAndVersionAnswersDoNotDependOnTheAccount() {
        for (String who : List.of(login, "nobody@example.test")) {
            for (String password : List.of(PASSWORD, WRONG)) {
                assertRefused(catchThrowable(() -> service().agreeAndAuthenticate(who, password, false, "1.1")),
                        Reason.AGREEMENT_MISSING, "1.1");
                for (String version : new String[] {"1.0", "2.0", "", null}) {
                    assertRefused(catchThrowable(() -> service().agreeAndAuthenticate(who, password, true, version)),
                            Reason.TERMS_CHANGED, "1.1");
                }
            }
        }
        assertThat(reads).as("계정을 조회하지 않는다").hasValue(0);
        assertThat(row("LOGINFAIL")).isEmpty();
        assertNoConsent();
    }

    @Test
    void wrongPasswordsOnTheConsentRequestUseTheLoginLimit() {
        for (int i = 0; i < LOGIN_LIMIT; i++) {
            assertRejected(() -> service().agreeAndAuthenticate(login, WRONG, true, "1.1"));
        }
        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));
        assertRejected(() -> service().authenticate(login, PASSWORD));
        assertNoConsent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "granted"})
    void agreeingNeverCreatesOrRevivesTheEntitlement(String state) {
        setEntitlement(state);
        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));
        assertThat(row("ENT#FINANCE_HARNESS").get("state").s()).isEqualTo(state);
        assertNoConsent();

        client.deleteItem(b -> b.tableName(IDENTITY).key(rowKey("ENT#FINANCE_HARNESS")));
        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));
        assertThat(row("ENT#FINANCE_HARNESS")).isEmpty();
        assertNoConsent();
    }

    @Test
    void anExistingConsentIsKeptButDoesNotHideARevokedEntitlement() {
        putConsent("1.1", 7);
        assertThat(service().agreeAndAuthenticate(login, PASSWORD, true, "1.1")).isNotNull();
        assertThat(consent("1.1").get("agreedAt")).isEqualTo(n(7));

        beforeWrite = () -> setEntitlement("REVOKED");
        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));
        assertThat(consent("1.1").get("agreedAt")).isEqualTo(n(7));
        assertThat(issued).hasValue(1);
    }

    // ---- 경쟁 -------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRevocationOrSuspensionBeforeTheWriteLeavesNothing(boolean revoke) {
        beforeWrite = () -> close(revoke);

        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));

        assertNoConsent();
        assertThat(issued).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRevocationOrSuspensionAfterTheWriteKeepsTheConsentButGivesNoToken(boolean revoke) {
        afterWrite = () -> close(revoke);

        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));

        assertThat(consent("1.1")).isNotEmpty();
        assertThat(issued).hasValue(0);
    }

    @Test
    void newTermsBetweenTheCheckAndTheWriteAreToldOnlyToAnEligibleAccount() {
        afterAdmissionRead = () -> now = NEXT_TERMS;
        assertRefused(catchThrowable(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1")),
                Reason.TERMS_CHANGED, "2.0");

        now = NOW;
        assertRejected(() -> service().agreeAndAuthenticate(login, WRONG, true, "1.1"));
        now = NOW;
        setEntitlement("REVOKED");
        assertRejected(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));

        assertNoConsent();
        assertThat(issued).hasValue(0);
    }

    @Test
    void newTermsBetweenTheWriteAndTheTokenAskAgain() {
        afterWrite = () -> now = NEXT_TERMS;

        assertRefused(catchThrowable(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1")),
                Reason.CONSENT_REQUIRED, "2.0");

        assertThat(consent("1.1")).isNotEmpty();
        assertThat(issued).hasValue(0);
    }

    @Test
    void anUnknownWriteResultGivesNoTokenAndTheNextRequestContinues() {
        afterWrite = () -> {
            throw SdkClientException.create("response lost");
        };
        assertThatThrownBy(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"))
                .isInstanceOf(AccountStatusStoreException.class);
        assertThat(issued).hasValue(0);

        afterWrite = () -> { };
        now = NOW + 60;
        assertThat(service().agreeAndAuthenticate(login, PASSWORD, true, "1.1")).isNotNull();
        assertThat(consent("1.1").get("agreedAt")).as("처음 시각").isEqualTo(n(NOW));
    }

    @Test
    void theSameConsentSentTogetherIsRecordedOnce() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Throwable>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return catchThrowable(() -> service().agreeAndAuthenticate(login, PASSWORD, true, "1.1"));
                }));
            }
            start.countDown();
            for (Future<Throwable> future : futures) {
                Throwable failure = future.get();
                assertThat(failure == null || failure instanceof AccountStatusStoreException).as("%s", failure).isTrue();
            }
        }
        assertThat(accountRows()).filteredOn(item -> item.get("sk").s().startsWith("CONSENT_TERMS#")).hasSize(1);
        assertThat(service().authenticate(login, PASSWORD)).isNotNull();
    }

    // ---- 도우미 ----------------------------------------------------------------------

    private FinanceReferenceAccessService service() {
        return service(TERMS);
    }

    private FinanceReferenceAccessService service(TermsCatalog catalog) {
        DynamoDbClient dynamo = new IamBoundedDynamoDb(hooked()).client();
        var statuses = new DynamoAccountStatusPortAdapter(new DynamoAccountStatusMirrorAdapter(dynamo, STATUS, clock));
        var entitlement = new DynamoFinanceEnrollmentAdapter(dynamo, IDENTITY);
        return FinanceReferenceAccessService.withAttemptLimit(
                new DynamoCredentialAdapter(dynamo, IDENTITY, ENCODER, clock, LOGIN_LIMIT, 900, new FixedKey()),
                id -> {
                    boolean active = statuses.findStatus(id).filter(AccountStatus.ACTIVE::equals).isPresent();
                    boolean granted = entitlement.isFinanceEnrolled(id);
                    afterAdmissionRead.run();
                    return active && granted;
                },
                new FinanceTerms(catalog, new DynamoTermsConsent(dynamo, IDENTITY),
                        new DynamoFinanceConsentAdapter(dynamo, IDENTITY, STATUS, 5), clock),
                subject -> {
                    issued.incrementAndGet();
                    return new IssuedFinanceReferenceAccessToken("token", Instant.ofEpochSecond(now + 300));
                },
                new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
    }

    private DynamoCredentialAdapter credentials() {
        return new DynamoCredentialAdapter(client, IDENTITY, ENCODER, clock, LOGIN_LIMIT, 900, new FixedKey());
    }

    private DynamoDbClient hooked() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, args) -> {
                    boolean write = method.getName().equals("transactWriteItems");
                    if (method.getName().equals("getItem")) {
                        reads.incrementAndGet();
                        AttributeValue sk = ((GetItemRequest) args[0]).key().get("sk");
                        if (consentReadsFail && sk != null && sk.s().startsWith("CONSENT_TERMS#")) {
                            throw SdkClientException.create("consent read down");
                        }
                    }
                    if (write) {
                        beforeWrite.run();
                    }
                    try {
                        Object result = method.invoke(client, args);
                        if (write) {
                            afterWrite.run();
                        }
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private int readsOfRejected(String who, String password) {
        reads.set(0);
        assertRejected(() -> service().authenticate(who, password));
        return reads.get();
    }

    private static void assertRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(InvalidCredentialsException.class);
    }

    private static void assertRefused(Throwable refused, Reason reason, String termsVersion) {
        assertThat(refused).isInstanceOfSatisfying(FinanceConsentException.class, consent -> {
            assertThat(consent.reason()).isEqualTo(reason);
            assertThat(consent.termsVersion()).isEqualTo(termsVersion);
        });
    }

    private void close(boolean revoke) {
        if (revoke) {
            setEntitlement("REVOKED");
        } else {
            setStatus("SUSPENDED");
        }
    }

    private void setStatus(String status) {
        put(STATUS, Map.of("accountId", s(account.toString()), "accountStatus", s(status), "version", n(1)));
    }

    private void setEntitlement(String state) {
        put(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("ENT#FINANCE_HARNESS"), "state", s(state)));
    }

    private void putConsent(String version, long at) {
        put(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#FINANCE_HARNESS#" + version), "agreedAt", n(at)));
    }

    private void assertNoConsent() {
        assertThat(accountRows()).noneMatch(item -> item.get("sk").s().startsWith("CONSENT_TERMS#"));
    }

    private Map<String, AttributeValue> consent(String version) {
        return row("CONSENT_TERMS#FINANCE_HARNESS#" + version);
    }

    private Map<String, AttributeValue> row(String sk) {
        return client.getItem(b -> b.tableName(IDENTITY).consistentRead(true).key(rowKey(sk))).item();
    }

    private Map<String, AttributeValue> rowKey(String sk) {
        return Map.of("pk", s("ACCT#" + account), "sk", s(sk));
    }

    private Map<String, AttributeValue> status() {
        return client.getItem(b -> b.tableName(STATUS).consistentRead(true).key(Map.of("accountId", s(account.toString())))).item();
    }

    /** 로그인 실패 횟수를 뺀 이 계정의 행. */
    private List<Map<String, AttributeValue>> accountRows() {
        return client.query(b -> b.tableName(IDENTITY).consistentRead(true).keyConditionExpression("pk = :pk")
                        .expressionAttributeValues(Map.of(":pk", s("ACCT#" + account)))).items().stream()
                .filter(item -> !"LOGINFAIL".equals(item.get("sk").s())).toList();
    }

    private static void put(String table, Map<String, AttributeValue> item) {
        client.putItem(b -> b.tableName(table).item(item));
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }

    private static final class FixedKey implements EmailIndexKeyProvider {
        @Override
        public byte[] hmacKey() {
            return new byte[32];
        }

        @Override
        public String keyId() {
            return "k1";
        }
    }
}
