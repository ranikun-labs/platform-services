package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiLoginFailureUniformityTest.Seen;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.FLOOR_NANOS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;

/** 인증 메일 요청·확인의 응답 통일(RPL-627): 저장소의 각 단계가 실패해도 응답 전체와 최소 시간이 같은지 본다. */
class DevAiVerificationFailureUniformityTest {

    private static final String PASSWORD = "correct-horse";

    /** 실패시킬 단계. 앞의 다섯은 장애 전체, 나머지는 한 종류의 행만 실패한다. */
    enum Fault {
        STATUS_READ(true), IDENTITY_READ(true), IDENTITY_UPDATE(true), LOOKUP_READ(true), CODE_READ(true), CODE_UPDATE(true),
        PROFILE_READ(false), EMAIL_READ(false), EMAIL_COUNT_READ(false), EMAIL_COUNT_UPDATE(false), SEND_COUNT_UPDATE(false),
        CODE_WRITE(false);

        final boolean everyRequestFails;

        Fault(boolean everyRequestFails) {
            this.everyRequestFails = everyRequestFails;
        }

        boolean hits(Object request) {
            if (request instanceof GetItemRequest get) {
                if (STATUS.equals(get.tableName())) {
                    return this == STATUS_READ;
                }
                return this == IDENTITY_READ || switch (get.key().get("sk").s()) {
                    case "OWNER" -> this == (get.key().get("pk").s().startsWith("LOGIN#") ? LOOKUP_READ : EMAIL_READ);
                    case "EMAILCODE" -> this == CODE_READ;
                    case "PROFILE" -> this == PROFILE_READ;
                    case "CODEATTEMPTS" -> this == EMAIL_COUNT_READ;
                    default -> false;
                };
            }
            if (request instanceof UpdateItemRequest update) {
                return this == IDENTITY_UPDATE || switch (update.key().get("sk").s()) {
                    case "EMAILCODE" -> this == CODE_UPDATE;
                    case "CODEATTEMPTS" -> this == EMAIL_COUNT_UPDATE;
                    case "CODESENDS" -> this == SEND_COUNT_UPDATE;
                    default -> false;
                };
            }
            return request instanceof PutItemRequest && this == CODE_WRITE;
        }
    }

    private interface Body {
        void run(DevAiAuthServices services, MockMvc mvc) throws Exception;
    }

    private final Env env = new Env();
    private Fault fault;
    private boolean transactionsFail;
    private boolean keysFail;

    private DynamoDbClient client() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    env.timing.now += 5_000_000L;
                    if (fault != null && args != null && fault.hits(args[0])
                            || transactionsFail && method.getName().equals("transactWriteItems")) {
                        throw InMemoryDynamoDb.sdkFailure("store down");
                    }
                    try {
                        return method.invoke(env.db, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private void with(Body body) {
        DynamoDbClient client = client();
        LazySecretKeyProvider.SecretFetcher fetcher = id -> {
            if (keysFail) {
                throw new IllegalStateException("secret down");
            }
            return env.fetcher.fetch(id);
        };
        new WebApplicationContextRunner()
                .withUserConfiguration(DevAiLoginFailureUniformityTest.Wiring.class)
                .withBean(DynamoDbClient.class, () -> client, definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> env.clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> env.timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> fetcher)
                .withPropertyValues(DevAiAuthFlowTest.BASE)
                .withPropertyValues("platform.identity.dev-ai-auth.ip-rate-limit.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
                    body.run(DevMailboxes.services(context), mvc);
                });
    }

    private Seen request(MockMvc mvc, String loginId) throws Exception {
        return timed(mvc, DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"" + loginId + "\"}");
    }

    private Seen confirm(MockMvc mvc, String loginId, String code) throws Exception {
        return timed(mvc, DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"" + loginId + "\",\"code\":\"" + code + "\"}");
    }

    /** 모든 응답은 같은 최소 시간 뒤에 나온다. */
    private Seen timed(MockMvc mvc, String path, String json) throws Exception {
        long start = env.timing.now;
        Seen seen = DevAiLoginFailureUniformityTest.seen(DevAiLoginFailureUniformityTest.send(mvc, path, json));
        assertThat(env.timing.now - start).as(json).isEqualTo(FLOOR_NANOS);
        return seen;
    }

    private static String email(String loginId) {
        return loginId + "@example.com";
    }

    private static String codeOf(DevAiAuthServices services, String loginId) {
        return DevMailboxes.of(services).peek(email(loginId)).orElseThrow();
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    /** 계정 상태별 로그인 ID와, 그 계정에 틀린 코드. */
    private Map<String, String> accounts(DevAiAuthServices services) {
        Map<String, String> accounts = new LinkedHashMap<>();
        accounts.put("nobody.dev", "000000");
        for (String id : List.of("fresh.dev", "coded.dev", "locked.dev", "capped.dev", "recent.dev")) {
            services.signup().signup(id, email(id), PASSWORD, DevMailboxes.AGREED);
            accounts.put(id, "000000");
        }
        for (String id : List.of("active.dev", "revoked.dev", "suspended.dev")) {
            env.signupAndVerify(services, id, email(id));
            accounts.put(id, "000000");
        }
        env.db.setAttribute(STATUS, statusKey("revoked.dev"), "devAiAccess", s("REVOKED"));
        env.db.setAttribute(STATUS, statusKey("suspended.dev"), "accountStatus", s("SUSPENDED"));
        for (String id : List.of("coded.dev", "locked.dev", "capped.dev")) {
            services.verification().request(id);
            accounts.put(id, wrong(codeOf(services, id)));
        }
        for (int i = 0; i < 3; i++) {
            services.verification().confirm("locked.dev", accounts.get("locked.dev"));
        }
        Map<String, AttributeValue> sends = env.db.items(IDENTITY).stream()
                .filter(i -> i.get("sk").s().equals("CODESENDS")).reduce((a, b) -> b).orElseThrow();
        env.db.setAttribute(IDENTITY, Map.of("pk", sends.get("pk"), "sk", sends.get("sk")), "attemptCount", n(10));
        env.clock.now = env.clock.now.plusSeconds(5);
        services.verification().request("recent.dev");
        accounts.put("recent.dev", wrong(codeOf(services, "recent.dev")));
        return accounts;
    }

    private Map<String, AttributeValue> statusKey(String loginId) {
        return Map.of("accountId", s(env.accountOf(loginId).toString()));
    }

    private List<Map<String, AttributeValue>> statuses(Map<String, String> accounts) {
        return accounts.keySet().stream().filter(id -> !id.equals("nobody.dev"))
                .map(id -> Map.copyOf(env.status(env.accountOf(id)))).toList();
    }

    private void assertUniform(MockMvc mvc, Map<String, String> accounts, int requestStatus, int confirmStatus) throws Exception {
        Seen confirmed = confirm(mvc, "another.dev", "000000");
        Seen requested = request(mvc, "another.dev");
        assertThat(confirmed.status()).isEqualTo(confirmStatus);
        assertThat(requested.status()).isEqualTo(requestStatus);
        var before = statuses(accounts);
        for (var account : accounts.entrySet()) {
            assertThat(confirm(mvc, account.getKey(), account.getValue())).as("confirm " + account.getKey()).isEqualTo(confirmed);
            assertThat(request(mvc, account.getKey())).as("request " + account.getKey()).isEqualTo(requested);
        }
        assertThat(statuses(accounts)).as("상태와 자격은 바뀌지 않는다").isEqualTo(before);
    }

    @Test
    void responsesAreUniformWhenEverythingWorks() {
        with((services, mvc) -> assertUniform(mvc, accounts(services), 202, 400));
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void responsesAreUniformWhenOneStepFails(Fault failing) {
        with((services, mvc) -> {
            Map<String, String> accounts = accounts(services);
            fault = failing;
            if (failing.everyRequestFails) {
                assertUniform(mvc, accounts, 503, 503);
            } else {
                assertUniform(mvc, accounts, 202, 400);
            }
        });
    }

    @Test
    void responsesAreUniformWhenTheKeyIsUnavailable() {
        Map<String, String> accounts = new LinkedHashMap<>();
        with((services, mvc) -> accounts.putAll(accounts(services)));
        // 새 컨텍스트는 키를 아직 읽지 않았다.
        keysFail = true;
        with((services, mvc) -> assertUniform(mvc, accounts, 503, 503));
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"STATUS_READ", "IDENTITY_READ", "IDENTITY_UPDATE", "LOOKUP_READ", "CODE_READ", "CODE_UPDATE"})
    void aFailedRequestChangesNothingAndTheSameCodeWorksAfterRecovery(Fault failing) {
        with((services, mvc) -> {
            services.signup().signup("retry.dev", email("retry.dev"), PASSWORD, DevMailboxes.AGREED);
            services.verification().request("retry.dev");
            String code = codeOf(services, "retry.dev");
            env.clock.now = env.clock.now.plusSeconds(5);
            var before = List.copyOf(env.db.items(IDENTITY));
            fault = failing;
            // 설정한 시도 상한(3회)보다 많이 실패해도 코드의 시도 횟수를 쓰지 않는다.
            for (int i = 0; i < 4; i++) {
                assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(503);
                assertThat(request(mvc, "retry.dev").status()).isEqualTo(503);
            }
            assertThat(env.db.items(IDENTITY)).containsExactlyInAnyOrderElementsOf(before);
            assertThat(DevMailboxes.of(services).sentCount(email("retry.dev"))).isEqualTo(1);
            assertThat(env.status(env.accountOf("retry.dev")).get("accountStatus").s()).isEqualTo("INACTIVE");
            fault = null;
            assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(200);
        });
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"PROFILE_READ", "EMAIL_COUNT_UPDATE"})
    void anUncheckedCodeIsNeverAcceptedAndWorksAfterRecovery(Fault failing) {
        with((services, mvc) -> {
            services.signup().signup("retry.dev", email("retry.dev"), PASSWORD, DevMailboxes.AGREED);
            services.verification().request("retry.dev");
            String code = codeOf(services, "retry.dev");
            fault = failing;
            assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(400);
            assertThat(env.status(env.accountOf("retry.dev")).get("accountStatus").s()).isEqualTo("INACTIVE");
            fault = null;
            assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(200);
        });
    }

    @Test
    void aFailedFinalWriteIsReportedAndTheSameCodeWorksAfterRecovery() {
        with((services, mvc) -> {
            services.signup().signup("retry.dev", email("retry.dev"), PASSWORD, DevMailboxes.AGREED);
            services.verification().request("retry.dev");
            String code = codeOf(services, "retry.dev");
            transactionsFail = true;
            assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(503);
            assertThat(env.status(env.accountOf("retry.dev"))).doesNotContainKey("devAiAccess");
            transactionsFail = false;
            assertThat(confirm(mvc, "retry.dev", code).status()).isEqualTo(200);
        });
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void operatorsSeeAFixedCodeWithoutIdentifiers(Fault failing) {
        with((services, mvc) -> {
            services.signup().signup("retry.dev", email("retry.dev"), PASSWORD, DevMailboxes.AGREED);
            services.verification().request("retry.dev");
            env.clock.now = env.clock.now.plusSeconds(5);
            String account = env.accountOf("retry.dev").toString();
            Logger root = (Logger) LoggerFactory.getLogger("com.ranikunlabs");
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            logs.start();
            root.addAppender(logs);
            fault = failing;
            try {
                confirm(mvc, "retry.dev", wrong(codeOf(services, "retry.dev")));
                request(mvc, "retry.dev");
            } finally {
                root.detachAppender(logs);
            }
            assertThat(logs.list).isNotEmpty().allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).matches("verification failure code=VERIFICATION_[A-Z_]+ error=\\w+ cause=\\w+");
                assertThat(event.getFormattedMessage()).doesNotContain(account).doesNotContain("retry");
                assertThat(event.getThrowableProxy()).isNull();
            });
        });
    }
}
