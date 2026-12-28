package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.RequestResult;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dev AI 인증용 DynamoDB 어댑터를 실제 엔진(DynamoDB Local, Testcontainers)으로 확인한다(RPL-446 검수 MINOR-3).
 * 메모리 대체가 가정한 조건식 의미를 실제 엔진으로 다시 본다: 가입 → 인증(Open Beta 자격 포함 5개 항목 Transact) → 로그인·refresh·재사용,
 * 시도 상한의 원자적 예약, 재발급 누적, 이메일 잠금 인수, 동의 토큰 단일 소비, 핸드오프 scope 기록.
 * 자격증명은 더미이고 실제 AWS에는 연결하지 않는다. Docker가 없으면 컨테이너 시작에서 실패한다.
 */
class DevAiDynamoLocalIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final String SUFFIX = UUID.randomUUID().toString().replace("-", "");
    private static final String IDENTITY = "identity-devai-" + SUFFIX;
    private static final String STATUS = "status-devai-" + SUFFIX;
    private static final String HANDOFF = "handoff-devai-" + SUFFIX;
    private static final String SIGNING_SECRET = "secret/signing";
    private static final String EMAIL_SECRET = "secret/email";
    private static DynamoDbClient client;

    @BeforeAll
    static void createTables() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        createTable(IDENTITY, "pk", "sk");
        createTable(STATUS, "accountId", null);
        createTable(HANDOFF, "nonceHash", null);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    private static void createTable(String name, String hashKey, String rangeKey) {
        CreateTableRequest.Builder builder = CreateTableRequest.builder().tableName(name).billingMode(BillingMode.PAY_PER_REQUEST);
        if (rangeKey == null) {
            builder.attributeDefinitions(AttributeDefinition.builder().attributeName(hashKey).attributeType(ScalarAttributeType.S).build())
                    .keySchema(KeySchemaElement.builder().attributeName(hashKey).keyType(KeyType.HASH).build());
        } else {
            builder.attributeDefinitions(
                            AttributeDefinition.builder().attributeName(hashKey).attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder().attributeName(rangeKey).attributeType(ScalarAttributeType.S).build())
                    .keySchema(
                            KeySchemaElement.builder().attributeName(hashKey).keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName(rangeKey).keyType(KeyType.RANGE).build());
        }
        client.createTable(builder.build());
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static Map<String, AttributeValue> item(String table, Map<String, AttributeValue> key) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder().tableName(table).key(key).consistentRead(true).build()).item();
        return item == null ? Map.of() : item;
    }

    private interface Body {
        void run(DevAiAuthServices services, MutableClock clock) throws Exception;
    }

    /** 시험마다 새 컨텍스트와 시계를 쓴다. 사용자 이름은 시험이 고유하게 정한다(테이블은 공유). */
    private static void withServices(Body body) {
        withServices(body, false);
    }

    private static void withServices(Body body, boolean emailLogin) {
        MutableClock clock = new MutableClock(Instant.now());
        byte[] signing = SecureTokenGenerator.bytes(48);
        byte[] email = SecureTokenGenerator.bytes(48);
        LazySecretKeyProvider.SecretFetcher fetcher =
                id -> new InMemorySecretFetcher().put(SIGNING_SECRET, signing).put(EMAIL_SECRET, email).fetch(id);
        new ApplicationContextRunner()
                .withUserConfiguration(DevAiAuthConfiguration.class)
                // 컨텍스트가 닫힐 때 공유 클라이언트를 닫지 않게 한다(destroy 메서드 추론 끄기).
                .withBean(DynamoDbClient.class, () -> client, definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> clock)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> fetcher)
                .withPropertyValues(
                        "spring.profiles.active=test",
                        "platform.identity.store=dynamodb",
                        "platform.identity.account-status.enabled=true",
                        "platform.identity.account-status.region=ap-northeast-2",
                        "platform.identity.account-status.account-status-table=" + STATUS,
                        "platform.identity.account-status.handoff-table=" + HANDOFF,
                        "platform.identity.account-status.clock-skew-seconds=30",
                        "platform.identity.dev-ai-auth.enabled=true",
                        "platform.identity.dev-ai-auth.environment=test",
                        "platform.identity.dev-ai-auth.identity-table=" + IDENTITY,
                        "platform.identity.dev-ai-auth.issuer=urn:test:issuer",
                        "platform.identity.dev-ai-auth.audience=test-audience",
                        "platform.identity.dev-ai-auth.signing-secret-id=" + SIGNING_SECRET,
                        "platform.identity.dev-ai-auth.email-key-secret-id=" + EMAIL_SECRET,
                        "platform.identity.dev-ai-auth.email-key-id=k1",
                        "platform.identity.dev-ai-auth.allowed-origins[0]=https://fe.example.test",
                        "platform.identity.dev-ai-auth.sender=dev",
                            "platform.identity.dev-ai-auth.terms=1.0|2020-01-01|reagree",
                            "platform.identity.dev-ai-auth.privacy-notice-version=1.0",
                        "platform.identity.dev-ai-auth.pending-window-seconds=86400",
                        "platform.identity.dev-ai-auth.code-ttl-seconds=600",
                        "platform.identity.dev-ai-auth.max-attempts=3",
                        "platform.identity.dev-ai-auth.resend-cooldown-seconds=1",
                        "PLATFORM_IDENTITY_DEVAIAUTH_EMAILLOGIN_ENABLED=" + emailLogin)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    try {
                        body.run(DevMailboxes.services(context), clock);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                });
    }

    private static UUID accountOf(String loginId) {
        return UUID.fromString(item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER"))).get("accountId").s());
    }

    private static String unique(String prefix) {
        return prefix + "." + UUID.randomUUID().toString().substring(0, 8);
    }

    /** 가입·인증을 끝낸 계정을 만든다(이메일 로그인 시험용). */
    private static String verifiedAccount(DevAiAuthServices services, String loginId, String email) {
        assertThat(services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
        assertThat(services.verification().request(loginId)).isEqualTo(RequestResult.ACCEPTED);
        assertThat(services.verification().confirm(loginId, DevMailboxes.of(services).peek(email).orElseThrow()))
                .isEqualTo(ConfirmOutcome.CONFIRMED);
        return loginId;
    }

    @Test
    void emailLoginSucceedsOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("mail");
            String email = loginId + "@example.com";
            verifiedAccount(services, loginId, email);
            assertThat(services.session().login(email, "correct-horse")).isInstanceOf(LoginSuccess.class);
        }, true);
    }

    @Test
    void emailWrongPasswordIsRefusedOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("mailwrong");
            String email = loginId + "@example.com";
            verifiedAccount(services, loginId, email);
            assertThat(services.session().login(email, "wrong-password"))
                    .isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
        }, true);
    }

    @Test
    void mixedIdAndEmailFailuresLockTheAccountOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("mixlock");
            String email = loginId + "@example.com";
            verifiedAccount(services, loginId, email);
            for (int i = 0; i < 5; i++) {
                assertThat(services.session().login(loginId, "wrong-password")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
                assertThat(services.session().login(email, "wrong-password")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
            }
            UUID account = accountOf(loginId);
            assertThat(item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("LOGINFAIL"))).get("failCount").n()).isEqualTo("10");
            assertThat(services.session().login(email, "correct-horse")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
            assertThat(services.session().login(loginId, "correct-horse")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
        }, true);
    }

    @Test
    void signupConfirmGrantLoginRefreshAndReuseWorkOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("real");
            String email = loginId + "@example.com";
            assertThat(services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            assertThat(services.verification().request(loginId)).isEqualTo(RequestResult.ACCEPTED);
            String code = DevMailboxes.of(services).peek(email).orElseThrow();
            // 5개 항목 Transact(코드 소비, ACTIVE+GRANTED, verifiedAt, 감사, 회수 표식 확인)가 실제 엔진에서 한 번에 통과한다(RPL-446).
            assertThat(services.verification().confirm(loginId, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            UUID account = accountOf(loginId);
            assertThat(item(STATUS, Map.of("accountId", s(account.toString()))).get("accountStatus").s()).isEqualTo("ACTIVE");
            assertThat(item(STATUS, Map.of("accountId", s(account.toString()))).get("devAiAccess").s()).isEqualTo("GRANTED");
            assertThat(item(IDENTITY, Map.of("pk", s("GRANT_PENDING#" + account), "sk", s("GRANT")))).isEmpty();

            LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse");
            RefreshSuccess next = (RefreshSuccess) services.session().refresh(login.refreshToken());
            assertThat(services.session().refresh(login.refreshToken())).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
            assertThat(services.session().refresh(next.refreshToken())).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
        });
    }

    /** 아이디 없는 가입(RPL-673): 표식 저장, 표식이 맞을 때만 확인, 확인 거래의 표식 비우기가 실제 엔진에서 통과한다. */
    @Test
    void emailSignupIsConfirmedOnlyWithItsOwnMarkerOnTheRealEngine() {
        withServices((services, clock) -> {
            String email = unique("mail") + "@example.com";
            String marker = emailSignup(services, email);
            String repeated = emailSignup(services, email);
            assertThat(services.verification().requestForSignup(email, repeated)).isEqualTo(RequestResult.ACCEPTED);
            assertThat(DevMailboxes.of(services).sentCount(email)).isZero();
            assertThat(services.verification().requestForSignup(email, marker)).isEqualTo(RequestResult.ACCEPTED);
            String code = DevMailboxes.of(services).peek(email).orElseThrow();

            Map<String, AttributeValue> login = client.scanPaginator(r -> r.tableName(IDENTITY).consistentRead(true)).items().stream()
                    .filter(row -> row.containsKey("serverIssued")).reduce((a, b) -> b).orElseThrow();
            Map<String, AttributeValue> markerKey = Map.of("pk", s("ACCT#" + login.get("accountId").s()), "sk", s("SIGNUPMARKER"));
            Map<String, AttributeValue> statusKey = Map.of("accountId", login.get("accountId"));
            assertThat(item(IDENTITY, markerKey)).containsOnlyKeys("pk", "sk", "markerHash", "expiresAt");

            String loginId = login.get("pk").s().substring("LOGIN#".length());
            assertThat(services.verification().confirm(loginId, code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(services.verification().confirmForSignup(email, repeated, code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(item(STATUS, statusKey).get("accountStatus").s()).isEqualTo("INACTIVE");

            assertThat(services.verification().confirmForSignup(email, marker, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertThat(item(STATUS, statusKey).get("accountStatus").s()).isEqualTo("ACTIVE");
            assertThat(item(IDENTITY, markerKey)).containsOnlyKeys("pk", "sk", "ttl");
            assertThat(services.verification().confirmForSignup(email, marker, code)).isEqualTo(ConfirmOutcome.REJECTED);
        });
    }

    private static String emailSignup(DevAiAuthServices services, String email) {
        return ((DevAiSignupService.EmailSignupAccepted) services.signup()
                .signupWithEmail(email, "correct-horse", DevMailboxes.AGREED)).signupMarker();
    }

    @Test
    void concurrentVerificationAndOperatorRevokeAlwaysEndRevokedOnTheRealEngine() {
        withServices((services, clock) -> {
            var revoker = new com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService(
                    new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, clock), clock, 30);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 10; round++) {
                    String loginId = unique("revrace");
                    String email = loginId + "@example.com";
                    services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
                    services.verification().request(loginId);
                    String code = DevMailboxes.of(services).peek(email).orElseThrow();
                    UUID account = accountOf(loginId);
                    CountDownLatch start = new CountDownLatch(1);
                    var confirm = pool.submit(() -> {
                        start.await();
                        return services.verification().confirm(loginId, code);
                    });
                    var revoke = pool.submit(() -> {
                        start.await();
                        // CLI(revoke --execute)와 같은 호출이다. 경합 상한(종료 코드 7)이면 운영자처럼 다시 실행한다.
                        for (int run = 1; ; run++) {
                            try {
                                return revoker.revokeDevAiByOperator(account,
                                        "arn:aws:sts::123456789012:assumed-role/ops/session-1", "승인 티켓 기준 회수");
                            } catch (com.ranikunlabs.platform.identity.application.port.accountstatus
                                    .AccountStatusMirrorConflictException conflict) {
                                if (run == 5) {
                                    throw conflict;
                                }
                            }
                        }
                    });
                    start.countDown();
                    try {
                        confirm.get();
                    } catch (java.util.concurrent.ExecutionException conflict) {
                        // 충돌이 재시도 상한까지 이어지면 저장소 장애(503)로 끝난다. 그 밖의 예외는 허용하지 않는다.
                        assertThat(conflict).hasCauseInstanceOf(
                                com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.class);
                    }
                    revoke.get();
                    assertThat(item(STATUS, Map.of("accountId", s(account.toString()))).get("devAiAccess").s()).isEqualTo("REVOKED");
                    DevAiAuthFlowTest.assertLoginDenied(services, accountOf(loginId), loginId);
                }
            } finally {
                pool.shutdown();
            }
        });
    }

    @Test
    void googleStateIsConsumedOnceWithinTheAllowedActionsOnTheRealEngine() throws Exception {
        var adapter = new DynamoOAuthStateAdapter(new IamBoundedDynamoDb(client).client(), IDENTITY);
        long now = Instant.now().getEpochSecond();
        String hash = UUID.randomUUID().toString();
        var state = new com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort.OAuthState(
                "verifier", "nonce", "client-42", "uid-1", "b".repeat(64), "read write", "c".repeat(64), now + 300);
        adapter.save(hash, state);
        assertThat(DynamoOAuthStateAdapterTest.winners(adapter, hash, now)).isEqualTo(1);
        var row = item(IDENTITY, Map.of("pk", s("OAUTHSTATE#" + hash), "sk", s("STATE")));
        assertThat(row).containsKey("consumedAt").doesNotContainKey("codeVerifier");

        String second = UUID.randomUUID().toString();
        adapter.save(second, state);
        assertThat(adapter.consume(second, now + 300)).as("만료").isEmpty();
        assertThat(adapter.consume(second, now)).contains(state);
        assertThat(adapter.consume(second, now)).as("재사용").isEmpty();
        assertThat(adapter.consume(UUID.randomUUID().toString(), now)).as("없음").isEmpty();
    }

    @Test
    void concurrentSendReservationsNeverExceedTheLimitOnTheRealEngine() throws Exception {
        var clock = new MutableClock(Instant.now());
        String index = "k1#" + UUID.randomUUID();
        var quota = new DynamoEmailSendQuota(client, IDENTITY, email -> index, clock, 10);
        ExecutorService pool = Executors.newFixedThreadPool(24);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return quota.reserve("a@example.com");
                }));
            }
            start.countDown();
            int granted = 0;
            for (Future<Boolean> f : futures) {
                granted += f.get() ? 1 : 0;
            }
            assertThat(granted).isEqualTo(10);
            clock.now = clock.now.plusSeconds(86_400);
            assertThat(quota.reserve("a@example.com")).isTrue();
            assertThat(item(IDENTITY, Map.of("pk", s("EMAIL#" + index), "sk", s("CODESENDS"))).get("attemptCount").n()).isEqualTo("1");
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void concurrentWrongCodesNeverExceedTheCapOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("race");
            String email = loginId + "@example.com";
            services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
            services.verification().request(loginId);
            String right = DevMailboxes.of(services).peek(email).orElseThrow();
            String wrong = right.equals("000000") ? "000001" : "000000";
            ExecutorService pool = Executors.newFixedThreadPool(12);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ConfirmOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return services.verification().confirm(loginId, wrong);
                }));
            }
            start.countDown();
            for (Future<ConfirmOutcome> f : futures) {
                assertThat(f.get()).isEqualTo(ConfirmOutcome.REJECTED);
            }
            pool.shutdown();
            UUID account = accountOf(loginId);
            assertThat(item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE"))).get("attempts").n()).isEqualTo("3");
            assertThat(services.verification().confirm(loginId, right)).isEqualTo(ConfirmOutcome.REJECTED);
        });
    }

    @Test
    void reissueKeepsTheAccumulatedAttemptsOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("reissue");
            String email = loginId + "@example.com";
            services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
            services.verification().request(loginId);
            String first = DevMailboxes.of(services).peek(email).orElseThrow();
            String wrong = first.equals("000000") ? "000001" : "000000";
            services.verification().confirm(loginId, wrong);
            services.verification().confirm(loginId, wrong);
            clock.now = clock.now.plusSeconds(5);
            services.verification().request(loginId);
            UUID account = accountOf(loginId);
            assertThat(item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE"))).get("attempts").n()).isEqualTo("2");
        });
    }

    @Test
    void oldAccountIsRejectedAfterAnotherAccountTookTheEmailLock() {
        withServices((services, clock) -> {
            String oldId = unique("old");
            String newId = unique("new");
            String email = "shared-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
            assertThat(services.signup().signup(oldId, email, "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            services.verification().request(oldId);
            String oldCode = DevMailboxes.of(services).peek(email).orElseThrow();
            clock.now = clock.now.plusSeconds(86_400 + 5);
            assertThat(services.signup().signup(newId, email, "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            // 잠금을 빼앗긴 옛 계정의 confirm은 실제 엔진에서도 Transact 조건(EMAIL# 소유자) 때문에 거부된다.
            assertThat(services.verification().confirm(oldId, oldCode)).isEqualTo(ConfirmOutcome.REJECTED);
            UUID oldAccount = accountOf(oldId);
            assertThat(item(STATUS, Map.of("accountId", s(oldAccount.toString()))).get("accountStatus").s()).isEqualTo("INACTIVE");
        });
    }

    @Test
    void concurrentReissueRequestsSendExactlyOneMailOnTheRealEngine() {
        withServices((services, clock) -> {
            String loginId = unique("burst");
            String email = loginId + "@example.com";
            services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
            services.verification().request(loginId);
            assertThat(DevMailboxes.of(services).sentCount(email)).isEqualTo(1);
            clock.now = clock.now.plusSeconds(5);
            int threads = 12;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return services.verification().request(loginId);
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
            pool.shutdown();
            // 쿨다운이 지난 뒤 동시에 온 12건 중 조건부 Put(issuedAt 일치)을 이긴 1건만 메일을 보낸다: 처음 1통 + 1통.
            assertThat(DevMailboxes.of(services).sentCount(email)).isEqualTo(2);
        });
    }

    // ---- G4 동의 토큰 단일 소비 ------------------------------------------------------

    private static ConsentConfirmTokenPort.Claim claim(String token, UUID account, String scope) {
        return new ConsentConfirmTokenPort.Claim(token, account, "client-42", "interaction-uid-0001", "b".repeat(64), scope, com.ranikunlabs.platform.identity.core.LoginEvidence.password(1_800_000_000L, "interaction-uid-0001", "r"));
    }

    @Test
    void consentTokenIsConsumedExactlyOnceUnderConcurrencyOnTheRealEngine() throws Exception {
        MutableClock clock = new MutableClock(Instant.now());
        DynamoConsentConfirmTokenAdapter adapter = new DynamoConsentConfirmTokenAdapter(client, IDENTITY, clock);
        UUID account = UUID.randomUUID();
        String token = adapter.issue(account, "client-42", "interaction-uid-0001", "b".repeat(64), "read write");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger consumed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                if (adapter.consume(claim(token, account, "read write")) == ConsentConfirmTokenPort.Outcome.CONSUMED) {
                    consumed.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();
        assertThat(consumed.get()).isEqualTo(1);
        assertThat(adapter.consume(claim(token, account, "read write"))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);
    }

    @Test
    void consentTokenScopeMismatchBurnsTheTokenAndExpiryIsJudgedByExpiresAtNotTtl() {
        MutableClock clock = new MutableClock(Instant.now());
        DynamoConsentConfirmTokenAdapter adapter = new DynamoConsentConfirmTokenAdapter(client, IDENTITY, clock);
        UUID account = UUID.randomUUID();
        String token = adapter.issue(account, "client-42", "interaction-uid-0001", "b".repeat(64), "read write");
        assertThat(adapter.consume(claim(token, account, "read"))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);
        // 불일치로 소각돼 올바른 scope로도 다시 쓸 수 없다.
        assertThat(adapter.consume(claim(token, account, "read write"))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);

        String expiring = adapter.issue(account, "client-42", "interaction-uid-0001", "b".repeat(64), "read write");
        clock.now = clock.now.plusSeconds(301);
        // TTL 정리는 아직 일어나지 않았어도(행이 남아 있다) 만료는 expiresAt 비교로 거부한다. 만료도 INVALID(403 균일).
        assertThat(adapter.consume(claim(expiring, account, "read write"))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);
        assertThat(adapter.consume(claim("never-issued", account, "read write"))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);
    }

    @Test
    void handoffRecordCarriesTheScopeOnTheRealEngine() {
        DynamoIdentityHandoffAdapter handoff = new DynamoIdentityHandoffAdapter(client, HANDOFF);
        String nonceHash = SecureTokenGenerator.uuidV4().toString().replace("-", "") + "0".repeat(32);
        UUID account = UUID.randomUUID();
        assertThat(handoff.putIfAbsent(HandoffRecord.loginBridge(nonceHash, account, "b".repeat(64), 1L, 61L,
                Instant.now().getEpochSecond() + 3600, 1L, "client-42", "interaction-uid-0001", "read write"))).isTrue();
        Map<String, AttributeValue> stored = item(HANDOFF, Map.of("nonceHash", s(nonceHash)));
        assertThat(stored.get("scope").s()).isEqualTo("read write");
        assertThat(stored.get("purpose").s()).isEqualTo("login_bridge");
        // 같은 nonce의 두 번째 쓰기는 거부된다.
        assertThat(handoff.putIfAbsent(HandoffRecord.loginBridge(nonceHash, account, "b".repeat(64), 1L, 61L,
                Instant.now().getEpochSecond() + 3600, 1L, "client-42", "interaction-uid-0001", "read write"))).isFalse();
    }

    /** 인수 조건(상태·자격·회수 표식)이 실제 엔진에서도 같은 트랜잭션으로 판정된다. 정지가 먼저면 인수가 없고, 정지는 항상 남는다. */
    @Test
    void takeoverAndSuspensionAtTheSameTimeKeepTheSuspensionOnTheRealEngine() {
        withServices((services, clock) -> {
            var iam = new IamBoundedDynamoDb(client);
            for (int round = 0; round < 10; round++) {
                String loginId = unique("take");
                String email = loginId + "@gmail.com";
                services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
                UUID earlier = accountOf(loginId);
                String index = "k9#" + UUID.randomUUID();
                var lockKey = Map.of("pk", s("EMAIL#" + index), "sk", s("OWNER"));
                client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", lockKey.get("pk"), "sk", lockKey.get("sk"),
                        "accountId", s(earlier.toString()))));
                var google = new DynamoGoogleAccountAdapter(iam.client(), IDENTITY, STATUS, clock, e -> index, 5);
                String sub = UUID.randomUUID().toString();
                UUID candidate = UUID.randomUUID();
                long now = clock.instant().getEpochSecond();
                boolean suspendFirst = round == 0;
                Runnable suspend = () -> client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(earlier.toString())))
                        .updateExpression("SET accountStatus = :s").expressionAttributeValues(Map.of(":s", s("SUSPENDED"))));
                if (suspendFirst) {
                    suspend.run();
                }
                try (var pool = Executors.newFixedThreadPool(2)) {
                    var taken = pool.submit(() -> GoogleSignups.confirm(iam.client(), IDENTITY, STATUS, google, sub, email, candidate, now));
                    var suspended = pool.submit(suspend);
                    boolean created;
                    try {
                        created = taken.get() instanceof com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort.Created;
                    } catch (java.util.concurrent.ExecutionException conflict) {
                        assertThat(conflict).hasCauseInstanceOf(
                                com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.class);
                        created = false;
                    }
                    try {
                        suspended.get();
                    } catch (java.util.concurrent.ExecutionException conflict) {
                        // 단일 UpdateItem이 트랜잭션과 부딪히면 엔진이 거부할 수 있다. 운영자처럼 다시 실행한다.
                        suspend.run();
                    }
                    if (suspendFirst) {
                        assertThat(created).isFalse();
                    }
                    assertThat(item(IDENTITY, lockKey).get("accountId").s()).isEqualTo((created ? candidate : earlier).toString());
                    assertThat(item(IDENTITY, Map.of("pk", s("EXT#google#" + sub), "sk", s("OWNER"))).isEmpty()).isNotEqualTo(created);
                    assertThat(item(STATUS, Map.of("accountId", s(earlier.toString()))).get("accountStatus").s()).isEqualTo("SUSPENDED");
                }
            }
        });
    }

    /** 감사가 함께 들어가는 세션 트랜잭션과 회전이 실제 엔진에서 통과하고 로그인 증거가 유지된다. */
    @Test
    void googleSessionWithAuditOpensAndRotatesKeepingItsEvidenceOnTheRealEngine() {
        withServices((services, clock) -> {
            var iam = new IamBoundedDynamoDb(client);
            UUID account = UUID.randomUUID();
            String sub = UUID.randomUUID().toString();
            GoogleSignups.confirm(iam.client(), IDENTITY, STATUS,
                    new DynamoGoogleAccountAdapter(iam.client(), IDENTITY, STATUS, clock, e -> "k9#" + sub, 5),
                    sub, "real@gmail.com", account, clock.instant().getEpochSecond());
            assertThat(item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#1.0"))).get("channel").s()).isEqualTo("google");
            // 재동의도 실제 엔진에서 한 번만 되고, 같은 버전의 기록은 하나다.
            var pendings = new DynamoGoogleSignupPendingAdapter(iam.client(), IDENTITY, STATUS, 5);
            long now = clock.instant().getEpochSecond();
            for (String version : new String[] {"2.0", "2.0"}) {
                String hash = UUID.randomUUID().toString();
                pendings.save(hash, new com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Pending(
                        com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind.REAGREEMENT,
                        null, null, account, null, null, null, null, now, now + 600));
                var consent = new com.ranikunlabs.platform.identity.application.port.devai.TermsConsent(version, "1.0", "google", false, now);
                assertThat(pendings.confirmReagreement(hash, account, now, consent, "web", now))
                        .isEqualTo(com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Reagreement.DONE);
                assertThat(pendings.confirmReagreement(hash, account, now, consent, "web", now))
                        .isEqualTo(com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Reagreement.EXPIRED);
            }
            var families = new DynamoRefreshTokenAdapter(iam.client(), IDENTITY, STATUS, clock, 5);
            var evidence = com.ranikunlabs.platform.identity.core.LoginEvidence.google(now - 42, "uid-A", "login-ref");
            var first = com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial.fromRawToken(sub + "-1");
            assertThat(families.open(account, first, new com.ranikunlabs.platform.identity.application.port.devai.SessionOpening(evidence,
                    new com.ranikunlabs.platform.identity.application.port.devai.SessionOpening.Audit("DEV_AI_GOOGLE_LOGIN", "connect", null))))
                    .isInstanceOf(com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.OpenResult.Opened.class);
            clock.now = clock.now.plusSeconds(30);
            var second = com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial.fromRawToken(sub + "-2");
            var rotated = (com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.RotationResult.Rotated) families.rotate(first, second);
            assertThat(rotated.login()).isEqualTo(evidence);
            var again = (com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.RotationResult.Rotated)
                    families.rotate(second, com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial.fromRawToken(sub + "-3"));
            assertThat(again.login()).isEqualTo(evidence);
        });
    }

    @Test
    void oneLoginServesOneConnectionRequestOnTheRealEngine() {
        withServices((services, clock) -> {
            var adapter = new DynamoConsentConfirmTokenAdapter(new IamBoundedDynamoDb(client).client(), IDENTITY, clock);
            UUID account = UUID.randomUUID();
            long at = clock.instant().getEpochSecond();
            String bearer = "b".repeat(64);
            java.util.function.BiFunction<String, String, ConsentConfirmTokenPort.Outcome> confirm = (token, uid) -> adapter.consume(
                    new ConsentConfirmTokenPort.Claim(token, account, "client-42", uid, bearer, "read write", com.ranikunlabs.platform.identity.core.LoginEvidence.password(at, uid, "r")));
            for (int retry = 0; retry < 2; retry++) {
                assertThat(confirm.apply(adapter.issue(account, "client-42", "uid-A", bearer, "read write"), "uid-A"))
                        .isEqualTo(ConsentConfirmTokenPort.Outcome.CONSUMED);
            }
            String other = adapter.issue(account, "client-42", "uid-B", bearer, "read write");
            assertThat(confirm.apply(other, "uid-B")).isEqualTo(ConsentConfirmTokenPort.Outcome.LOGIN_ALREADY_USED);
            assertThat(adapter.consume(new ConsentConfirmTokenPort.Claim(other, account, "client-42", "uid-B", bearer, "read write", com.ranikunlabs.platform.identity.core.LoginEvidence.password(at + 1, "uid-B", "r"))))
                    .as("거부된 확정은 토큰을 소비하지 않는다").isEqualTo(ConsentConfirmTokenPort.Outcome.CONSUMED);
        });
    }

    /** 연결 확인(부록 M.7)의 조건식을 실제 엔진에서 돌린다. 쓰는 동작은 허용된 네 가지뿐이다. */
    @Test
    void theConnectConfirmationRunsOnTheRealEngineWithTheFourAllowedActions() {
        withServices((services, clock) -> {
            var iam = new IamBoundedDynamoDb(client);
            var store = new DynamoConnectCodeStore(iam.client(), IDENTITY, email -> "k1#" + email, 5);
            var tokens = new DynamoConsentConfirmTokenAdapter(iam.client(), IDENTITY, clock);
            UUID account = UUID.randomUUID();
            String email = unique("connect") + "@example.com";
            long now = clock.instant().getEpochSecond();
            var key = new com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore.Key(account, "uid-A");
            java.util.function.BiFunction<String, Integer, com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore.Check> check =
                    (hash, sends) -> new com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore.Check(
                            "client-42", "ref-1", hash, now + 300, 0, sends, now, null);
            assertThat(store.find(key)).isEmpty();
            assertThat(store.saveCode(key, null, check.apply("h1", 1))).isTrue();
            assertThat(store.saveCode(key, null, check.apply("h0", 1))).as("동시 첫 발송").isFalse();
            var first = store.find(key).orElseThrow();
            assertThat(store.raiseAttempts(key, first)).isTrue();
            assertThat(store.raiseAttempts(key, first)).isFalse();
            assertThat(store.saveCode(key, first, check.apply("h2", 2))).isTrue();
            assertThat(store.markVerified(key, first, now)).as("바뀐 코드").isFalse();
            var second = store.find(key).orElseThrow();
            assertThat(second.attempts()).as("재발송은 시도 횟수를 되돌리지 않는다").isEqualTo(1);
            assertThat(store.markVerified(key, second, now + 300)).as("만료").isFalse();

            var login = com.ranikunlabs.platform.identity.core.LoginEvidence.google(now, "uid-A", "ref-1");
            String bearer = "b".repeat(64);
            String token = tokens.issue(account, "client-42", "uid-A", bearer, "read write");
            var claim = new ConsentConfirmTokenPort.Claim(token, account, "client-42", "uid-A", bearer, "read write", login);
            assertThat(tokens.connectConfirmed(account, "client-42", "uid-A", "ref-1")).isFalse();
            assertThat(tokens.consume(claim)).isEqualTo(ConsentConfirmTokenPort.Outcome.CONNECT_NOT_CONFIRMED);
            assertThat(store.markVerified(key, second, now)).isTrue();
            assertThat(store.markVerified(key, second, now)).isFalse();
            assertThat(store.saveCode(key, second, check.apply("h3", 3))).as("확인을 덮어쓰지 않는다").isFalse();
            assertThat(tokens.connectConfirmed(account, "client-42", "uid-A", "ref-1")).isTrue();
            assertThat(tokens.connectConfirmed(account, "client-42", "uid-A", "ref-2")).isFalse();
            assertThat(tokens.consume(claim)).isEqualTo(ConsentConfirmTokenPort.Outcome.CONSUMED);
            assertThat(tokens.consume(claim)).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);

            for (int i = 0; i < 10; i++) {
                assertThat(store.reserveSend(email, now)).isTrue();
            }
            assertThat(store.reserveSend(email, now)).isFalse();
            assertThat(store.attemptsExhausted(email, now)).isFalse();
            store.audit(account, "DEV_AI_CONNECT_CODE_SENT", "client-42", true, now);
            assertThat(iam.used()).isSubsetOf(IamBoundedDynamoDb.GET, IamBoundedDynamoDb.PUT, IamBoundedDynamoDb.UPDATE, IamBoundedDynamoDb.CHECK);
        });
    }
}
