package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiPasswordResetConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.DevPasswordResetMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.DevPasswordResetMailbox.Kind;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiPasswordResetHttpConfiguration;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginUnauthenticated;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.Audit;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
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
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 비밀번호 재설정(인증 계약 부록 P)을 HTTP 요청부터 저장까지 실제 DynamoDB 엔진(내장 DynamoDB Local)으로 확인한다.
 * 시험 이름 옆의 P-T 번호는 부록 P.10의 시험 번호다. 저장소 호출은 Identity Lambda에 허용된 네 동작만 통과한다.
 */
@ExtendWith(OutputCaptureExtension.class)
class DevAiPasswordResetFlowTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final String ORIGIN = "https://fe.example.test";
    private static final String OLD = "correct-horse";
    private static final String NEW = "new-battery-staple";
    private static final String PREFIX = "/api/v1/auth/dev-ai/password-reset/";
    private static final long SKEW = 10;
    private static final long FLOOR_MILLIS = 1_500;
    private static final int DAILY_LIMIT = 100_000;
    private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4);
    private static final byte[] SIGNING_KEY = "s".repeat(48).getBytes();
    private static final byte[] EMAIL_KEY = "e".repeat(48).getBytes();

    private static DynamoDBProxyServer server;
    private static DynamoDbClient engine;

    /** 저장소 요청 직전에 실행된다. 예외를 던지면 장애, 다른 쓰기를 하면 경합이다. */
    private Consumer<Object> beforeCall = request -> { };
    /** 요청이 반영된 직후에 실행된다. 예외를 던지면 응답 유실이다. */
    private Consumer<Object> afterCall = request -> { };
    private final MutableClock clock = new MutableClock(Instant.now());
    private final VirtualTiming timing = new VirtualTiming();

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        engine = DynamoDbClient.builder().endpointOverride(URI.create("http://localhost:" + port)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        createTable(STATUS, "accountId");
        createTable(IDENTITY, "pk", "sk");
        createTable("handoff", "nonceHash");
    }

    private static void createTable(String name, String... keys) {
        List<AttributeDefinition> attributes = new ArrayList<>();
        List<KeySchemaElement> schema = new ArrayList<>();
        for (String key : keys) {
            attributes.add(AttributeDefinition.builder().attributeName(key).attributeType(ScalarAttributeType.S).build());
            schema.add(KeySchemaElement.builder().attributeName(key).keyType(schema.isEmpty() ? KeyType.HASH : KeyType.RANGE).build());
        }
        engine.createTable(table -> table.tableName(name).attributeDefinitions(attributes).keySchema(schema)
                .billingMode(BillingMode.PAY_PER_REQUEST));
    }

    @AfterAll
    static void stop() throws Exception {
        engine.close();
        server.stop();
    }

    /** 기다리지 않고, 요청이 최소 응답 시간까지 기다렸는지만 센다. */
    private static final class VirtualTiming implements ResponseTimeFloor.Timing {
        private final AtomicLong now = new AtomicLong();

        @Override
        public long nanoTime() {
            return now.get();
        }

        @Override
        public void sleepNanos(long nanos) {
            now.addAndGet(nanos);
        }
    }

    private void advance(long seconds) {
        clock.now = clock.now.plusSeconds(seconds);
    }

    private DynamoDbClient hooked() {
        return (DynamoDbClient) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    boolean call = args != null && args.length == 1 && method.getName().matches("getItem|putItem|updateItem|transactWriteItems");
                    if (call) {
                        beforeCall.accept(args[0]);
                    }
                    Object result;
                    try {
                        result = method.invoke(engine, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                    if (call) {
                        afterCall.accept(args[0]);
                    }
                    return result;
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({DevAiAuthConfiguration.class, DevAiPasswordResetConfiguration.class,
            DevAiAuthHttpConfiguration.class, DevAiPasswordResetHttpConfiguration.class})
    static class Wiring {
        /** 나머지 경로는 인증이 필요한 배포를 흉내 낸다. */
        @Bean
        @Order(100)
        SecurityFilterChain everythingElse(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(requests -> requests.anyRequest().authenticated()).build();
        }
    }

    /** 재설정이 막아야 하는 동의·해제 경로(부록 P.6). 운영에서는 계정 상태 설정이 만드는 Bean을 직접 만든다. */
    @Configuration(proxyBeanMethods = false)
    @Import({com.ranikunlabs.platform.identity.DevAiConsentTokenStoreConfiguration.class,
            com.ranikunlabs.platform.identity.adapter.http.DevAiConsentHttpConfiguration.class,
            com.ranikunlabs.platform.identity.adapter.http.DevAiDisconnectHttpConfiguration.class})
    static class ConnectRoutes {
        @Bean
        com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort mirror(DynamoDbClient dynamo, Clock clock) {
            return new DynamoAccountStatusMirrorAdapter(dynamo, STATUS, clock);
        }

        @Bean
        com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService handoff(
                com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort mirror, DynamoDbClient dynamo,
                DynamoConsentConfirmTokenAdapter tokens, Clock clock) {
            return new com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService(mirror,
                    new DynamoIdentityHandoffAdapter(dynamo, "handoff"), tokens, tokens, clock, SKEW, new java.security.SecureRandom(), true);
        }
    }

    /** P-T17: 재설정 전에 발급된 access는 만료 전이라도 동의 확정과 연결 해제에 쓸 수 없다. 재설정 뒤의 로그인은 쓸 수 있다. */
    @Test
    void anAccessIssuedBeforeTheResetIsRefusedByConsentAndDisconnect() {
        runner("platform.identity.dev-ai.consent-confirm.enabled=true", "platform.identity.disconnect.enabled=true",
                "platform.identity.dev-ai.fe-origin=" + ORIGIN, "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
                "platform.identity.dev-ai.consent-clients[0].name=Test App", "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write")
                .withUserConfiguration(ConnectRoutes.class).run(context -> {
                    assertThat(context).hasNotFailed();
                    App app = new App((WebApplicationContext) context.getSourceApplicationContext());
                    User user = user();
                    String before = ((LoginSuccess) app.services.session().login(user.loginId, OLD)).access().value();
                    assertThat(disconnect(app, before)).startsWith("200 ");
                    assertThat(consentConfirm(app, before)).as("인증은 통과하고 동의 토큰에서 거부된다").startsWith("403 ");

                    assertThat(app.confirm(user.email, app.codeFor(user), NEW).getStatus()).isEqualTo(200);
                    clock.now = clock.now.plusSeconds(SKEW + 1);
                    assertThat(disconnect(app, before)).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
                    assertThat(consentConfirm(app, before)).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");

                    String after = ((LoginSuccess) app.services.session().login(user.loginId, NEW)).access().value();
                    assertThat(disconnect(app, after)).startsWith("200 ");
                    assertThat(consentConfirm(app, after)).startsWith("403 ");
                });
    }

    private static String disconnect(App app, String access) throws Exception {
        return connectRoute(app, "disconnect/handoff", access, "{\"clientId\":\"client-42\",\"disconnectKey\":\"key-" + UUID.randomUUID()
                + "\",\"bindingHash\":\"" + "c".repeat(64) + "\",\"interactionUid\":\"uid-A\"}");
    }

    private static String consentConfirm(App app, String access) throws Exception {
        return connectRoute(app, "consent/confirm", access, "{\"clientId\":\"client-42\",\"interactionUid\":\"uid-A\",\"bindingHash\":\""
                + "c".repeat(64) + "\",\"consentToken\":\"" + "x".repeat(43) + "\",\"scope\":\"read write\"}");
    }

    private static String connectRoute(App app, String path, String access, String json) throws Exception {
        var response = app.mvc.perform(post("/api/v1/auth/dev-ai/" + path).contentType(MediaType.APPLICATION_JSON).header("Origin", ORIGIN)
                .header("Authorization", "Bearer " + access).content(json)).andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString();
    }

    /** 서버가 아이디를 만든 계정(RPL-673): 메일에 아이디가 없고, 응답과 발송은 아이디를 정한 계정과 같다. */
    @Test
    void theResetMailNeverCarriesAServerIssuedLoginId(CapturedOutput output) {
        String email = "issued" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        runner("platform.identity.dev-ai-auth.terms=1.0|2020-01-01|reagree", "platform.identity.dev-ai-auth.privacy-notice-version=1.0").run(context -> {
                    assertThat(context).hasNotFailed();
                    var services = DevMailboxes.services(context.getSourceApplicationContext());
                    String marker = ((com.ranikunlabs.platform.identity.application.devai.DevAiSignupService.EmailSignupAccepted) services.signup()
                            .signupWithEmail(email, OLD, DevMailboxes.AGREED)).signupMarker();
                    services.verification().requestForSignup(email, marker);
                    services.verification().confirmForSignup(email, marker, DevMailboxes.of(services).peek(email).orElseThrow());
                });
        runner().run(context -> {
            App app = new App((WebApplicationContext) context.getSourceApplicationContext());
            String loginId = engine.scanPaginator(scan -> scan.tableName(IDENTITY)).items().stream()
                    .filter(row -> row.containsKey("serverIssued")).findFirst().orElseThrow().get("pk").s().substring("LOGIN#".length());
            User chosen = user();

            var issuedResponse = app.request(email);
            var chosenResponse = app.request(chosen.email);
            assertThat(issuedResponse.getStatus()).isEqualTo(202).isEqualTo(chosenResponse.getStatus());
            assertThat(issuedResponse.getContentAsString()).isEqualTo(chosenResponse.getContentAsString()).doesNotContain(loginId);
            assertThat(issuedResponse.getHeaderNames()).isEqualTo(chosenResponse.getHeaderNames());
            assertThat(app.mailbox.sentTo(email)).singleElement().satisfies(mail -> assertThat(mail.loginId()).isNull());
            assertThat(app.mailbox.sentTo(chosen.email)).singleElement()
                    .satisfies(mail -> assertThat(mail.loginId()).isEqualTo(chosen.loginId));

            var issuedChange = app.confirm(email, app.mailbox.sentTo(email).getLast().code(), NEW);
            var chosenChange = app.confirm(chosen.email, app.mailbox.sentTo(chosen.email).getLast().code(), NEW);
            assertThat(issuedChange.getStatus()).isEqualTo(200).isEqualTo(chosenChange.getStatus());
            assertThat(issuedChange.getContentAsString()).isEqualTo(chosenChange.getContentAsString());
            assertThat(app.mailbox.sentTo(email)).hasSameSizeAs(app.mailbox.sentTo(chosen.email))
                    .allSatisfy(mail -> assertThat(mail.loginId()).isNull());

            // 감사 기록과 로그에도 없다.
            assertThat(engine.scanPaginator(scan -> scan.tableName(IDENTITY)).items().stream()
                    .filter(row -> row.get("sk").s().startsWith("AUDIT#")).map(Object::toString)).noneMatch(row -> row.contains(loginId));
            assertThat(output.getAll()).doesNotContain(loginId);
        });
    }

    private WebApplicationContextRunner runner(String... extra) {
        LazySecretKeyProvider.SecretFetcher secrets =
                id -> new InMemorySecretFetcher().put("signing", SIGNING_KEY).put("email", EMAIL_KEY).fetch(id);
        return new WebApplicationContextRunner().withUserConfiguration(Wiring.class)
                .withBean(DynamoDbClient.class, () -> new IamBoundedDynamoDb(hooked()).client(),
                        definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> ENCODER)
                .withBean(Clock.class, () -> clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> secrets)
                .withPropertyValues("spring.profiles.active=test", "platform.identity.store=dynamodb",
                        "platform.identity.account-status.enabled=true",
                        "platform.identity.account-status.region=us-east-1",
                        "platform.identity.account-status.account-status-table=" + STATUS,
                        "platform.identity.account-status.handoff-table=handoff",
                        "platform.identity.account-status.clock-skew-seconds=" + SKEW,
                        "platform.identity.dev-ai-auth.enabled=true",
                        "platform.identity.dev-ai-auth.environment=test",
                        "platform.identity.dev-ai-auth.identity-table=" + IDENTITY,
                        "platform.identity.dev-ai-auth.issuer=urn:test", "platform.identity.dev-ai-auth.audience=test",
                        "platform.identity.dev-ai-auth.signing-secret-id=signing",
                        "platform.identity.dev-ai-auth.email-key-secret-id=email",
                        "platform.identity.dev-ai-auth.email-key-id=k1",
                        "platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN,
                        "platform.identity.dev-ai-auth.sender=dev",
                        "platform.identity.dev-ai-auth.pending-window-seconds=86400",
                        "platform.identity.dev-ai-auth.code-ttl-seconds=600", "platform.identity.dev-ai-auth.max-attempts=5",
                        "platform.identity.dev-ai-auth.resend-cooldown-seconds=60",
                        "platform.identity.dev-ai-auth.verification-min-response-millis=" + FLOOR_MILLIS,
                        // 주소별 제한은 따로 시험한다. 여기서는 이메일별 한도를 본다.
                        "platform.identity.dev-ai-auth.ip-rate-limit.enabled=false",
                        "platform.identity.dev-ai-auth.password-reset.daily-mail-limit=" + DAILY_LIMIT)
                .withPropertyValues(extra);
    }

    private final class App {
        final MockMvc mvc;
        final DevAiAuthServices services;
        final DevPasswordResetMailbox mailbox;

        App(WebApplicationContext context) {
            mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
            services = context.getBean(DevAiAuthServices.class);
            mailbox = context.getBeanProvider(DevPasswordResetMailbox.class).getIfAvailable();
        }

        MockHttpServletResponse send(String path, String json, String origin) {
            var request = post(PREFIX + path).contentType(MediaType.APPLICATION_JSON).content(json);
            if (origin != null) {
                request.header("Origin", origin);
            }
            try {
                return mvc.perform(request).andReturn().getResponse();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }

        MockHttpServletResponse request(String email) {
            return send("request", "{\"email\":\"" + email + "\"}", ORIGIN);
        }

        MockHttpServletResponse confirm(String email, String code, String password) {
            return send("confirm", "{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"newPassword\":\"" + password + "\"}", ORIGIN);
        }

        /** 코드를 요청하고 메일로 받은 값을 돌려준다. */
        String codeFor(User user) {
            int before = codes(user).size();
            assertThat(request(user.email).getStatus()).isEqualTo(202);
            assertThat(codes(user)).hasSize(before + 1);
            return codes(user).getLast();
        }

        List<String> codes(User user) {
            return mailbox.sentTo(user.email).stream().filter(mail -> mail.kind() == Kind.CODE).map(DevPasswordResetMailbox.Mail::code).toList();
        }

        boolean canLogin(User user, String password) {
            return services.session().login(user.loginId, password) instanceof LoginSuccess;
        }
    }

    private interface Body {
        void run(App app) throws Exception;
    }

    private void with(Body body, String... extra) {
        runner(extra).run(context -> {
            assertThat(context).hasNotFailed();
            body.run(new App(context));
        });
    }

    private static void assertChanged(MockHttpServletResponse response) {
        assertThat(body(response)).contains("\"status\":\"password_changed\"");
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private static void assertCodeInvalid(MockHttpServletResponse response) {
        assertThat(body(response)).isEqualTo("{\"error\":\"CODE_INVALID\"}");
        assertThat(response.getStatus()).isEqualTo(403);
    }

    private static void assertUnavailable(MockHttpServletResponse response) {
        assertThat(body(response)).isEqualTo("{\"error\":\"temporarily_unavailable\"}");
        assertThat(response.getStatus()).isEqualTo(503);
    }

    private static String body(MockHttpServletResponse response) {
        return new String(response.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    // ---- 계정 준비 -------------------------------------------------------------------------

    private record User(UUID id, String loginId, String email) {
    }

    private static User newUser() {
        String loginId = "user." + UUID.randomUUID().toString().substring(0, 8);
        return new User(UUID.randomUUID(), loginId, loginId + "@example.com");
    }

    private User user() {
        return user("ACTIVE", "GRANTED");
    }

    private User user(String status, String access) {
        User user = newUser();
        lock(user.email, user.id, true);
        profile(user);
        password(user, 1L);
        status(user.id, status, access);
        return user;
    }

    private void lock(String email, UUID owner, boolean verified) {
        Map<String, AttributeValue> row = new HashMap<>(Map.of("accountId", s(owner.toString())));
        row.put(verified ? "verifiedAt" : "pendingExpiresAt", n(1));
        put(emailPk(email), "OWNER", row);
    }

    private void profile(User user) {
        put("ACCT#" + user.id, "PROFILE", Map.of("primaryEmail", s(user.email)));
    }

    private void password(User user, Long version) {
        put("LOGIN#" + user.loginId, "OWNER", Map.of("accountId", s(user.id.toString())));
        Map<String, AttributeValue> row = new HashMap<>(Map.of("loginId", s(user.loginId), "passwordHash", s(ENCODER.encode(OLD))));
        if (version != null) {
            row.put("credentialRevision", n(version));
        }
        put("ACCT#" + user.id, "CRED#PASSWORD", row);
    }

    private void status(UUID id, String status, String access) {
        engine.putItem(put -> put.tableName(STATUS).item(Map.of("accountId", s(id.toString()), "accountStatus", s(status),
                "devAiAccess", s(access), "version", n(1))));
    }

    private static void put(String pk, String sk, Map<String, AttributeValue> attributes) {
        Map<String, AttributeValue> item = new HashMap<>(attributes);
        item.put("pk", s(pk));
        item.put("sk", s(sk));
        engine.putItem(request -> request.tableName(IDENTITY).item(item));
    }

    private static String emailPk(String email) {
        return "EMAIL#" + new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex("email", "k1",
                id -> new InMemorySecretFetcher().put("email", EMAIL_KEY).fetch(id))).indexKey(email);
    }

    private static Map<String, AttributeValue> row(String pk, String sk) {
        return engine.getItem(get -> get.tableName(IDENTITY).key(Map.of("pk", s(pk), "sk", s(sk))).consistentRead(true)).item();
    }

    private static Map<String, AttributeValue> code(User user) {
        return row("ACCT#" + user.id, "PWRESETCODE");
    }

    private static Map<String, AttributeValue> credential(User user) {
        return row("ACCT#" + user.id, "CRED#PASSWORD");
    }

    private static Map<String, AttributeValue> status(User user) {
        return engine.getItem(get -> get.tableName(STATUS).key(Map.of("accountId", s(user.id.toString()))).consistentRead(true)).item();
    }

    private static List<Map<String, AttributeValue>> audits(User user, String action) {
        return engine.query(query -> query.tableName(IDENTITY).consistentRead(true)
                        .keyConditionExpression("pk = :pk AND begins_with(sk, :audit)")
                        .expressionAttributeValues(Map.of(":pk", s("ACCT#" + user.id), ":audit", s("AUDIT#")))).items().stream()
                .filter(item -> action.equals(item.get("action").s())).toList();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    /** 비밀번호를 바꾸는 트랜잭션인지 본다. */
    private static boolean isChange(Object request) {
        return request instanceof TransactWriteItemsRequest transaction && transaction.transactItems().size() == 6;
    }

    /** 비밀번호 변경 트랜잭션 직전에 한 번만 실행한다. */
    private void onceBeforeChange(Runnable action) {
        beforeCall = request -> {
            if (isChange(request)) {
                beforeCall = ignored -> { };
                action.run();
            }
        };
    }

    private static SdkClientException outage() {
        return SdkClientException.create("storage outage");
    }

    // ---- 정상 흐름과 세션 ---------------------------------------------------------------------

    /** P-T1, P-T14, P-T26. */
    @Test
    void theCodeSetsANewPasswordAndEndsEveryEarlierLogin() {
        with(app -> {
            User user = user();
            LoginSuccess phone = (LoginSuccess) app.services.session().login(user.loginId, OLD);
            LoginSuccess laptop = (LoginSuccess) app.services.session().login(user.loginId, OLD);
            String code = app.codeFor(user);
            assertThat(app.mailbox.sentTo(user.email).getFirst().loginId()).isEqualTo(user.loginId);
            long changedAt = clock.instant().getEpochSecond();

            MockHttpServletResponse changed = app.confirm(user.email, code, NEW);

            assertChanged(changed);
            assertThat(body(changed)).contains("\"loginAvailableAfter\":" + (SKEW + 1));
            assertThat(app.mailbox.sentTo(user.email).getLast().kind()).isEqualTo(Kind.CHANGED);
            assertThat(status(user)).containsEntry("revokedAfter", n(changedAt + SKEW)).containsEntry("mcpRevokedAfter", n(changedAt + SKEW))
                    .containsEntry("version", n(2)).containsEntry("accountStatus", s("ACTIVE")).containsEntry("devAiAccess", s("GRANTED"));
            assertThat(credential(user)).containsEntry("credentialRevision", n(2)).containsEntry("passwordChangedAt", n(changedAt));
            assertThat(audits(user, "DEV_AI_PASSWORD_RESET_REQUESTED")).hasSize(1);
            assertThat(audits(user, "DEV_AI_PASSWORD_CHANGED")).hasSize(1);

            assertThat(app.services.session().refresh(phone.refreshToken())).isNotInstanceOf(RefreshSuccess.class);
            advance(SKEW);
            assertThat(app.canLogin(user, NEW)).isFalse();
            advance(1);
            assertThat(app.canLogin(user, OLD)).isFalse();
            LoginSuccess fresh = (LoginSuccess) app.services.session().login(user.loginId, NEW);
            assertThat(app.services.session().refresh(fresh.refreshToken())).isInstanceOf(RefreshSuccess.class);
            assertThat(app.services.session().refresh(laptop.refreshToken())).isNotInstanceOf(RefreshSuccess.class);
        });
    }

    /** P-T31. 버전이 없던 자격증명도 로그인하고 재설정할 수 있다. */
    @Test
    void credentialsWithoutAVersionStillWork() {
        with(app -> {
            User user = user();
            password(user, null);
            assertThat(app.canLogin(user, OLD)).isTrue();
            assertChanged(app.confirm(user.email, app.codeFor(user), NEW));
            assertThat(credential(user)).containsEntry("credentialRevision", n(1));
            advance(SKEW + 1);
            assertThat(app.canLogin(user, NEW)).isTrue();
        });
    }

    /** P-T15. 버전이 있는 계정과 없는 계정 모두 옛 비밀번호로 세션이 열리지 않는다. 폐기 시각이 지난 뒤여도 같다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLoginCheckedWithTheOldPasswordCannotOpenASessionAfterTheChange(boolean versioned) {
        with(app -> {
            User user = user();
            password(user, versioned ? 1L : null);
            String code = app.codeFor(user);
            beforeCall = request -> {
                if (request instanceof TransactWriteItemsRequest) {
                    beforeCall = ignored -> { };
                    assertChanged(app.confirm(user.email, code, NEW));
                    // 폐기 시각만으로는 막히지 않는 상황을 만든다.
                    status(user.id, "ACTIVE", "GRANTED");
                }
            };
            assertThat(app.services.session().login(user.loginId, OLD)).isInstanceOf(LoginUnauthenticated.class);
        });
    }

    /** P-T16. */
    @Test
    void noRefreshTokenSurvivesARaceWithTheChange() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            with(app -> {
                for (int round = 0; round < 10; round++) {
                    User user = user();
                    LoginSuccess login = (LoginSuccess) app.services.session().login(user.loginId, OLD);
                    String code = app.codeFor(user);
                    var refresh = pool.submit(() -> app.services.session().refresh(login.refreshToken()));
                    var change = pool.submit(() -> app.confirm(user.email, code, NEW));
                    // 충돌이 재시도 상한까지 이어지면 503이다. 코드는 그대로라 다시 낼 수 있다.
                    if (change.get().getStatus() == 503) {
                        assertChanged(app.confirm(user.email, code, NEW));
                    }
                    if (refresh.get() instanceof RefreshSuccess rotated) {
                        assertThat(app.services.session().refresh(rotated.refreshToken())).isNotInstanceOf(RefreshSuccess.class);
                    }
                    assertThat(app.services.session().refresh(login.refreshToken())).isNotInstanceOf(RefreshSuccess.class);
                    advance(1);
                }
            });
        }
    }

    /** P-T23. */
    @Test
    void theChangeClearsTheLoginLock() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            for (int i = 0; i < 10; i++) {
                app.canLogin(user, "wrong-password");
            }
            assertThat(app.canLogin(user, OLD)).isFalse();
            assertChanged(app.confirm(user.email, code, NEW));
            advance(SKEW + 1);
            assertThat(app.canLogin(user, NEW)).isTrue();
        });
    }

    // ---- 계정 구분을 드러내지 않음 ----------------------------------------------------------------

    /** 부록 P.3의 계정 종류. 재설정할 수 있는 계정은 넣지 않는다. */
    private Map<String, User> ineligible() {
        User google = newUser();
        lock(google.email, google.id, true);
        profile(google);
        status(google.id, "ACTIVE", "GRANTED");
        User unverified = user("INACTIVE", "GRANTED");
        lock(unverified.email, unverified.id, false);
        User unknown = user("SOMETHING_NEW", "GRANTED");
        User noStatus = user();
        engine.deleteItem(delete -> delete.tableName(STATUS).key(Map.of("accountId", s(noStatus.id.toString()))));
        return Map.of("missing", newUser(), "google", google, "unverified", unverified, "suspended", user("SUSPENDED", "GRANTED"),
                "withdrawn", user("WITHDRAWN", "REVOKED"), "unknown status", unknown, "no status row", noStatus);
    }

    private String fingerprint(MockHttpServletResponse response) {
        Map<String, List<Object>> headers = new java.util.TreeMap<>();
        response.getHeaderNames().forEach(name -> headers.put(name, response.getHeaderValues(name)));
        return response.getStatus() + body(response) + headers;
    }

    /** P-T2, P-T3. 최소 응답 시간도 같다. 실제 시간 분포(P-T4)는 DEV에서 잰다. */
    @Test
    void theResponsesDoNotRevealTheKindOfAccount() {
        with(app -> {
            User eligible = user();
            long start = timing.nanoTime();
            String accepted = fingerprint(app.request(eligible.email));
            assertThat(timing.nanoTime() - start).isEqualTo(FLOOR_MILLIS * 1_000_000);
            assertThat(accepted).startsWith("202{\"status\":\"accepted\"}").contains("no-store");
            String rejected = fingerprint(app.confirm(eligible.email, wrong(app.codes(eligible).getLast()), NEW));
            assertThat(rejected).startsWith("403{\"error\":\"CODE_INVALID\"}").contains("no-store");

            ineligible().forEach((kind, user) -> {
                long before = timing.nanoTime();
                assertThat(fingerprint(app.request(user.email))).as(kind).isEqualTo(accepted);
                assertThat(fingerprint(app.confirm(user.email, "123456", NEW))).as(kind).isEqualTo(rejected);
                assertThat(timing.nanoTime() - before).as(kind).isEqualTo(2 * FLOOR_MILLIS * 1_000_000);
                assertThat(app.mailbox.sentTo(user.email).stream().map(DevPasswordResetMailbox.Mail::kind)).as(kind)
                        .isEqualTo(kind.equals("google") ? List.of(Kind.GOOGLE_NOTICE) : List.of());
                // 계정이 없는 이메일도 같은 방식으로 센다. 기록에는 정리 시각이 있다.
                assertThat(row(emailPk(user.email), "PWRESETATTEMPTS")).as(kind).containsEntry("attemptCount", n(1)).containsKey("ttl");
                assertThat(row(emailPk(user.email), "PWRESETSENDS")).as(kind).containsEntry("attemptCount", n(1)).containsKey("ttl");
                assertThat(credential(user).getOrDefault("credentialRevision", n(1))).as(kind).isEqualTo(n(1));
            });
        });
    }

    /** 공통 준비가 느려도 계정별 처리에 쓸 최소 응답 시간은 그대로다. */
    @Test
    void theMinimumTimeStartsAfterTheSharedPreparation() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            boolean[] slow = {false};
            beforeCall = request -> {
                if (slow[0]) {
                    slow[0] = false;
                    timing.now.addAndGet(700 * 1_000_000L);
                }
            };
            long expected = (700 + FLOOR_MILLIS) * 1_000_000;
            for (String email : List.of(user.email, newUser().email)) {
                slow[0] = true;
                long start = timing.nanoTime();
                app.request(email);
                assertThat(timing.nanoTime() - start).isEqualTo(expected);
                slow[0] = true;
                start = timing.nanoTime();
                app.confirm(email, wrong(code), NEW);
                assertThat(timing.nanoTime() - start).isEqualTo(expected);
            }
        });
    }

    /** 이메일 잠금을 인수당한 옛 계정이 아니라 현재 주인만 대상이다. */
    @Test
    void onlyTheCurrentOwnerOfTheEmailIsReset() {
        with(app -> {
            User previous = user();
            User owner = new User(UUID.randomUUID(), newUser().loginId, previous.email);
            profile(owner);
            password(owner, 1L);
            status(owner.id, "ACTIVE", "GRANTED");
            lock(owner.email, owner.id, true);
            assertChanged(app.confirm(owner.email, app.codeFor(owner), NEW));
            assertThat(credential(owner)).containsEntry("credentialRevision", n(2));
            assertThat(credential(previous)).containsEntry("credentialRevision", n(1));
        });
    }

    /** P-T22. */
    @Test
    void aRevokedAccountCanChangeItsPasswordButStillCannotLogIn() {
        with(app -> {
            User user = user("ACTIVE", "REVOKED");
            assertChanged(app.confirm(user.email, app.codeFor(user), NEW));
            advance(SKEW + 1);
            assertThat(app.canLogin(user, NEW)).isFalse();
            assertThat(status(user)).containsEntry("devAiAccess", s("REVOKED"));
        });
    }

    // ---- 코드 -----------------------------------------------------------------------------

    /** P-T6. */
    @Test
    void aSignupCodeAndAResetCodeCannotReplaceEachOther() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            String signupHash = new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex("email", "k1",
                    id -> new InMemorySecretFetcher().put("email", EMAIL_KEY).fetch(id))).hash(user.id, code);
            assertThat(code(user).get("codeHash").s()).isNotEqualTo(signupHash);

            Map<String, AttributeValue> swapped = new HashMap<>(code(user));
            String resetHash = swapped.put("codeHash", s(signupHash)).s();
            engine.putItem(put -> put.tableName(IDENTITY).item(swapped));
            assertCodeInvalid(app.confirm(user.email, code, NEW));

            swapped.put("codeHash", s(resetHash));
            swapped.put("sk", s("EMAILCODE"));
            engine.putItem(put -> put.tableName(IDENTITY).item(swapped));
            assertThat(app.services.verification().confirm(user.loginId, code).name()).isEqualTo("REJECTED");
        });
    }

    /** P-T7. */
    @Test
    void theCodeWorksUntilTheSecondItExpires() {
        with(app -> {
            User inTime = user();
            User late = user();
            String first = app.codeFor(inTime);
            String second = app.codeFor(late);
            advance(599);
            assertChanged(app.confirm(inTime.email, first, NEW));
            advance(1);
            assertCodeInvalid(app.confirm(late.email, second, NEW));
        });
    }

    /** P-T8. */
    @Test
    void fiveWrongCodesLockUntilTheOriginalExpiry() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            for (int i = 0; i < 5; i++) {
                assertCodeInvalid(app.confirm(user.email, wrong(code), NEW));
            }
            assertCodeInvalid(app.confirm(user.email, code, NEW));
            assertThat(audits(user, "DEV_AI_PASSWORD_RESET_LOCKED")).hasSize(1);
            advance(599);
            assertThat(app.request(user.email).getStatus()).isEqualTo(202);
            assertThat(app.codes(user)).hasSize(1);
            assertCodeInvalid(app.confirm(user.email, code, NEW));
            advance(1);
            assertChanged(app.confirm(user.email, app.codeFor(user), NEW));
        });
    }

    /** P-T10. 다시 보내면 이전 코드는 무효이고 시도 횟수는 이어진다. */
    @Test
    void aNewCodeReplacesTheOldOneAndKeepsTheAttemptCount() {
        with(app -> {
            User user = user();
            String first = app.codeFor(user);
            assertCodeInvalid(app.confirm(user.email, wrong(first), NEW));
            advance(60);
            String second = app.codeFor(user);
            assertThat(code(user)).containsEntry("attempts", n(1));
            if (!first.equals(second)) {
                assertCodeInvalid(app.confirm(user.email, first, NEW));
            }
            assertChanged(app.confirm(user.email, second, NEW));
        });
    }

    /** P-T9. 코드를 새로 받아도 이메일별 시도는 24시간 동안 이어 센다. */
    @Test
    void theTwentyFirstAttemptForAnEmailIsRefused() {
        with(app -> {
            User user = user();
            for (int i = 0; i < 20; i++) {
                if (i % 4 == 0) {
                    advance(601);
                    app.codeFor(user);
                }
                assertCodeInvalid(app.confirm(user.email, wrong(app.codes(user).getLast()), NEW));
            }
            assertCodeInvalid(app.confirm(user.email, app.codes(user).getLast(), NEW));
            assertThat(code(user)).containsEntry("attempts", n(4));
            advance(86_400);
            assertChanged(app.confirm(user.email, app.codeFor(user), NEW));
        });
    }

    /** P-T13. */
    @Test
    void theSameCodeSentTwiceAtOnceChangesThePasswordOnce() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            with(app -> {
                for (int round = 0; round < 10; round++) {
                    User user = user();
                    String code = app.codeFor(user);
                    Callable<Integer> confirm = () -> app.confirm(user.email, code, NEW).getStatus();
                    List<Integer> statuses = new ArrayList<>();
                    for (var result : pool.invokeAll(List.of(confirm, confirm))) {
                        statuses.add(result.get());
                    }
                    // 진 쪽은 CODE_INVALID다. 충돌이 재시도 상한까지 이어지면 503일 수 있다. 성공은 하나뿐이다.
                    assertThat(statuses).filteredOn(status -> status == 200).hasSize(1);
                    assertThat(statuses).filteredOn(status -> status != 200).allMatch(status -> status == 403 || status == 503);
                    assertThat(credential(user)).containsEntry("credentialRevision", n(2));
                    assertThat(audits(user, "DEV_AI_PASSWORD_CHANGED")).hasSize(1);
                }
            });
        }
    }

    /** P-T27. */
    @Test
    void malformedInputIsRefusedBeforeAnyAttemptIsCounted() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            assertThat(app.confirm(user.email, code, "short").getStatus()).isEqualTo(400);
            assertThat(app.confirm(user.email, code, "가".repeat(25)).getStatus()).isEqualTo(400);
            assertThat(app.confirm(user.email, "12345", NEW).getStatus()).isEqualTo(400);
            assertThat(app.confirm("not-an-email", code, NEW).getStatus()).isEqualTo(400);
            for (String json : List.of("{}", "[]", "null", "{\"email\":1}", "{\"email\":\"a@example.com\",\"extra\":\"x\"}")) {
                var refused = app.send("request", json, ORIGIN);
                assertThat(refused.getStatus()).as(json).isEqualTo(400);
                assertThat(body(refused)).as(json).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");
            }
            assertThat(code(user)).containsEntry("attempts", n(0));
            assertThat(row(emailPk(user.email), "PWRESETATTEMPTS")).isEmpty();
            assertChanged(app.confirm(user.email, code, NEW));
        });
    }

    // ---- 발송 한도 --------------------------------------------------------------------------

    /** P-T11(간격, 하루 통수), P-T12. */
    @Test
    void sendLimitsKeepTheCurrentCodeAndDoNotTouchTheSignupQuota() {
        with(app -> {
            User user = user();
            String first = app.codeFor(user);
            advance(59);
            assertThat(app.request(user.email).getStatus()).isEqualTo(202);
            assertThat(app.codes(user)).containsExactly(first);
            advance(1);
            for (int i = 0; i < 4; i++) {
                app.codeFor(user);
                advance(60);
            }
            assertThat(app.request(user.email).getStatus()).isEqualTo(202);
            assertThat(app.codes(user)).hasSize(5);
            assertThat(row(emailPk(user.email), "CODESENDS")).isEmpty();
            assertChanged(app.confirm(user.email, app.codes(user).getLast(), NEW));
            // 완료 메일은 한도로 막히지 않는다.
            assertThat(app.mailbox.sentTo(user.email).getLast().kind()).isEqualTo(Kind.CHANGED);
        });
    }

    /** P-T11(전체 한도), P-T34. */
    @Test
    void theDailyMailLimitStopsMailAndAlertsWithoutChangingTheResponse(CapturedOutput output) {
        // 다른 시험이 쓰지 않는 날짜에서 센다.
        advance(30L * 86_400);
        with(app -> {
            List<User> users = List.of(user(), user(), user(), user(), user());
            users.subList(0, 3).forEach(app::codeFor);
            assertThat(output).doesNotContain("PASSWORD_RESET_MAIL_LIMIT");
            app.codeFor(users.get(3));
            assertThat(output).contains("PASSWORD_RESET_MAIL_LIMIT_80_PERCENT").doesNotContain("PASSWORD_RESET_MAIL_LIMIT_REACHED");
            app.codeFor(users.get(4));
            assertThat(output).contains("PASSWORD_RESET_MAIL_LIMIT_REACHED");

            advance(60);
            User first = users.getFirst();
            String code = app.codes(first).getLast();
            assertThat(app.request(first.email).getStatus()).isEqualTo(202);
            assertThat(app.codes(first)).containsExactly(code);
            assertChanged(app.confirm(first.email, code, NEW));
        }, "platform.identity.dev-ai-auth.password-reset.daily-mail-limit=5");
    }

    // ---- 경합과 장애 ------------------------------------------------------------------------

    /** P-T21. 재설정 직전에 끼어든 정지·탈퇴·회수의 결과가 남는다. */
    @Test
    void aStatusChangeThatWinsTheRaceIsKept() {
        with(app -> {
            var operator = new DynamoAccountStatusStoreAdapter(engine, STATUS, IDENTITY, clock);
            for (AccountStatus next : List.of(AccountStatus.SUSPENDED, AccountStatus.WITHDRAWN)) {
                User user = user();
                String code = app.codeFor(user);
                long marker = clock.instant().getEpochSecond() + 500;
                onceBeforeChange(() -> assertThat(operator.transition(user.id, operator.read(user.id).orElseThrow(), next, 2,
                        marker, marker, new Audit("TEST", clock.instant(), null, null))).isEqualTo(WriteResult.COMMITTED));
                assertCodeInvalid(app.confirm(user.email, code, NEW));
                assertThat(status(user)).containsEntry("accountStatus", s(next.name())).containsEntry("revokedAfter", n(marker));
                assertThat(credential(user)).containsEntry("credentialRevision", n(1));
            }

            User revoked = user();
            String code = app.codeFor(revoked);
            long marker = clock.instant().getEpochSecond() + 500;
            onceBeforeChange(() -> assertThat(operator.revokeDevAi(revoked.id, operator.read(revoked.id).orElseThrow(), 2, marker))
                    .isEqualTo(WriteResult.COMMITTED));
            var changed = app.confirm(revoked.email, code, NEW);
            assertChanged(changed);
            // 더 뒤에 있던 폐기 시각은 낮아지지 않고, 안내하는 대기 시간도 그 값을 따른다.
            assertThat(body(changed)).contains("\"loginAvailableAfter\":501");
            assertThat(status(revoked)).containsEntry("devAiAccess", s("REVOKED")).containsEntry("mcpRevokedAfter", n(marker));
        });
    }

    /** P-T24. 어느 항목이 어긋나도 비밀번호, 폐기 시각, 코드가 그대로다. */
    @Test
    void whenAnyPartOfTheChangeFailsNothingChanges() {
        with(app -> {
            Map<String, Consumer<User>> rejected = Map.of(
                    "code replaced", user -> set("ACCT#" + user.id, "PWRESETCODE", "codeHash", s("other")),
                    "email taken", user -> lock(user.email, UUID.randomUUID(), true),
                    "password removed", user -> engine.deleteItem(delete -> delete.tableName(IDENTITY)
                            .key(Map.of("pk", s("ACCT#" + user.id), "sk", s("CRED#PASSWORD")))));
            rejected.forEach((reason, change) -> {
                User user = user();
                String code = app.codeFor(user);
                onceBeforeChange(() -> change.accept(user));
                assertCodeInvalid(app.confirm(user.email, code, NEW));
                assertUnchanged(user);
            });

            User racing = user();
            String code = app.codeFor(racing);
            long[] version = {10};
            beforeCall = request -> {
                if (isChange(request)) {
                    set("ACCT#" + racing.id, "CRED#PASSWORD", "credentialRevision", n(version[0]++));
                }
            };
            assertUnavailable(app.confirm(racing.email, code, NEW));
            assertThat(version[0]).isEqualTo(13);
            assertUnchanged(racing);

            // 감사를 포함해 트랜잭션을 쓰지 못한 장애. 같은 코드로 다시 시도할 수 있고 시도 횟수는 되돌리지 않는다.
            beforeCall = request -> {
                if (isChange(request)) {
                    throw outage();
                }
            };
            assertUnavailable(app.confirm(racing.email, code, NEW));
            assertUnchanged(racing);
            beforeCall = request -> { };
            assertThat(code(racing)).containsEntry("attempts", n(2));
            assertChanged(app.confirm(racing.email, code, NEW));
        });
    }

    private static void set(String pk, String sk, String name, AttributeValue value) {
        engine.updateItem(update -> update.tableName(IDENTITY).key(Map.of("pk", s(pk), "sk", s(sk)))
                .updateExpression("SET #n = :v").expressionAttributeNames(Map.of("#n", name))
                .expressionAttributeValues(Map.of(":v", value)));
    }

    private static void assertUnchanged(User user) {
        assertThat(status(user)).doesNotContainKeys("revokedAfter", "mcpRevokedAfter").containsEntry("version", n(1));
        assertThat(credential(user)).doesNotContainKey("passwordChangedAt");
        assertThat(code(user)).doesNotContainKey("consumedAt");
        assertThat(audits(user, "DEV_AI_PASSWORD_CHANGED")).isEmpty();
    }

    /** P-T25(응답 유실). */
    @Test
    void aLostCommitResponseKeepsTheNewPassword() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            afterCall = request -> {
                if (isChange(request)) {
                    throw outage();
                }
            };
            assertUnavailable(app.confirm(user.email, code, NEW));
            afterCall = request -> { };
            assertCodeInvalid(app.confirm(user.email, code, NEW));
            advance(SKEW + 1);
            assertThat(app.canLogin(user, NEW)).isTrue();
        });
    }

    /** P-T33. 503은 모든 요청에 똑같이 나오는 장애와, 맞는 코드를 낸 뒤의 저장 실패에만 쓴다. */
    @Test
    void aFailureLimitedToOneAccountLooksLikeANormalResponse() {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            for (String broken : List.of(emailPk(user.email), "ACCT#" + user.id)) {
                beforeCall = request -> {
                    if (request instanceof GetItemRequest get && s(broken).equals(get.key().get("pk"))) {
                        throw outage();
                    }
                };
                assertThat(app.request(user.email).getStatus()).isEqualTo(202);
                assertCodeInvalid(app.confirm(user.email, code, NEW));
            }
            beforeCall = request -> {
                if (request instanceof GetItemRequest get && STATUS.equals(get.tableName())) {
                    throw outage();
                }
            };
            for (String email : List.of(user.email, newUser().email)) {
                assertUnavailable(app.request(email));
                assertUnavailable(app.confirm(email, code, NEW));
            }
            beforeCall = request -> { };
            assertChanged(app.confirm(user.email, code, NEW));
        });
    }

    // ---- 스위치, Origin, 기록 ------------------------------------------------------------------

    /** P-T28. */
    @Test
    void resetWorksWhileSignupIsClosed() {
        with(app -> {
            User user = user();
            assertChanged(app.confirm(user.email, app.codeFor(user), NEW));
        }, "platform.identity.dev-ai-auth.signup-enabled=false");
    }

    @Test
    void bothPathsAreNotFoundWithoutADailyMailLimit() {
        runner("platform.identity.dev-ai-auth.password-reset.daily-mail-limit=").run(context -> {
            App app = new App(context);
            assertThat(app.request("someone@example.com").getStatus()).isEqualTo(404);
            assertThat(app.confirm("someone@example.com", "123456", NEW).getStatus()).isEqualTo(404);
        });
    }

    /** 배포에서 쓰는 환경변수 이름으로 값을 읽는다. 예전 스위치가 false로 남아 있어도 제공한다. */
    @Test
    void theDocumentedEnvironmentVariablesAreRead() {
        runner().withInitializer(context -> {
            var sources = context.getEnvironment().getPropertySources();
            sources.addFirst(new org.springframework.core.env.SystemEnvironmentPropertySource("lambda-systemEnvironment", Map.of(
                    "PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_ENABLED", "false",
                    "PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_DAILYMAILLIMIT", "7",
                    "PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_MAILTIMEOUTMILLIS", "900")));
            org.springframework.boot.context.properties.source.ConfigurationPropertySources.attach(context.getEnvironment());
        }).withPropertyValues("platform.identity.dev-ai-auth.password-reset.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            var settings = context.getBean(com.ranikunlabs.platform.identity.DevAiPasswordResetProperties.class);
            assertThat(settings.dailyMailLimit()).isEqualTo(7);
            assertThat(settings.mailTimeoutMillis()).isEqualTo(900);
            assertThat(new App(context).request(newUser().email).getStatus()).isEqualTo(202);
        });
    }

    /** P-T29. */
    @Test
    void requestsFromAnotherOriginAreRefused() {
        with(app -> {
            User user = user();
            for (String origin : new String[] {null, "https://evil.example.test", ORIGIN + ".evil.test", "null"}) {
                assertThat(app.send("request", "{\"email\":\"" + user.email + "\"}", origin).getStatus()).isEqualTo(403);
                assertThat(app.send("confirm", "{\"email\":\"" + user.email + "\",\"code\":\"123456\",\"newPassword\":\"" + NEW + "\"}", origin)
                        .getStatus()).isEqualTo(403);
            }
            assertThat(app.mailbox.sentTo(user.email)).isEmpty();
            var allowed = app.request(user.email);
            assertThat(allowed.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
            assertThat(allowed.getHeader("Access-Control-Expose-Headers")).isEqualTo("Retry-After");
            assertThat(allowed.getHeader("Access-Control-Allow-Credentials")).isNull();
        });
    }

    @Test
    void eachAddressIsLimitedInItsOwnBucket() {
        with(app -> {
            for (int i = 0; i < 5; i++) {
                assertThat(app.request(newUser().email).getStatus()).isEqualTo(202);
            }
            assertThat(app.request(newUser().email).getStatus()).isEqualTo(429);
            for (int i = 0; i < 20; i++) {
                assertCodeInvalid(app.confirm(newUser().email, "123456", NEW));
            }
            assertThat(app.confirm(newUser().email, "123456", NEW).getStatus()).isEqualTo(429);
        }, "platform.identity.dev-ai-auth.ip-rate-limit.enabled=true");
    }

    /** P-T30. */
    @Test
    void logsAndAuditsHoldNoPersonalOrSecretValues(CapturedOutput output) {
        with(app -> {
            User user = user();
            String code = app.codeFor(user);
            for (int i = 0; i < 5; i++) {
                app.confirm(user.email, wrong(code), NEW);
            }
            advance(601);
            String second = app.codeFor(user);
            beforeCall = request -> {
                if (isChange(request)) {
                    throw outage();
                }
            };
            app.confirm(user.email, second, NEW);
            beforeCall = request -> { };
            assertChanged(app.confirm(user.email, second, NEW));

            for (String action : List.of("DEV_AI_PASSWORD_RESET_REQUESTED", "DEV_AI_PASSWORD_RESET_LOCKED", "DEV_AI_PASSWORD_CHANGED")) {
                assertThat(audits(user, action)).isNotEmpty()
                        .allSatisfy(audit -> assertThat(audit).containsOnlyKeys("pk", "sk", "action", "at", "result"));
            }
            assertThat(output.getAll()).contains("PASSWORD_RESET_CHANGE_UNAVAILABLE")
                    .doesNotContain(user.email, user.loginId, NEW, user.id.toString(), code(user).get("codeHash").s());
            assertThat(code(user)).containsOnlyKeys("pk", "sk", "codeHash", "issuedAt", "expiresAt", "attempts", "consumedAt", "ttl");
        });
    }

    /** 값이 빠졌거나 메일 대기 시간이 최소 응답 시간보다 짧지 않으면 재설정 서비스가 없고, 로그인 서비스는 뜬다. */
    @Test
    void unsafeSettingsKeepTheResetClosed() {
        String reset = "platform.identity.dev-ai-auth.password-reset.";
        for (String setting : List.of("daily-mail-limit=", "daily-mail-limit=0", "mail-timeout-millis=0", "mail-timeout-millis=" + FLOOR_MILLIS,
                "mail-timeout-millis=" + (FLOOR_MILLIS - 500))) {
            runner(reset + setting).run(context -> assertThat(context).as(setting).hasNotFailed()
                    .doesNotHaveBean(com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService.class)
                    .hasSingleBean(DevAiAuthServices.class));
        }
        runner(reset + "mail-timeout-millis=" + (FLOOR_MILLIS - 501)).run(context -> assertThat(context).hasNotFailed()
                .hasSingleBean(com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService.class));
    }
}
