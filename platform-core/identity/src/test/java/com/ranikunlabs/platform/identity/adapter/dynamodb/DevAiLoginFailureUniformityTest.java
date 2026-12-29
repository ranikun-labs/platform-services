package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.FLOOR_NANOS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 비밀번호 로그인 실패 응답 통일(RPL-627): 실제 필터 체인을 거친 응답 전체·횟수·시간·로그를 비교한다. */
class DevAiLoginFailureUniformityTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String PASSWORD = "correct-horse";
    private static final long STORE_CALL_NANOS = 5_000_000L;

    private final Env env = new Env();
    private boolean statusReadsFail;
    private boolean signingKeyFails;
    private boolean counterResetFails;

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({DevAiAuthConfiguration.class, DevAiAuthHttpConfiguration.class})
    static class Wiring {
    }

    /** 밖에서 보이는 응답 전체. */
    record Seen(int status, String body, Map<String, List<Object>> headers) {
    }

    private interface Body {
        void run(DevAiAuthServices services, MockMvc mvc) throws Exception;
    }

    /** 저장소 호출마다 가상 시간이 흐른다. 상태 테이블 읽기나 횟수 초기화 쓰기만 실패시킬 수 있다. */
    private DynamoDbClient client() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    env.timing.now += STORE_CALL_NANOS;
                    if (statusReadsFail && args != null && args[0] instanceof GetItemRequest get && STATUS.equals(get.tableName())) {
                        throw InMemoryDynamoDb.sdkFailure("store down");
                    }
                    if (counterResetFails && args != null && args[0] instanceof UpdateItemRequest update
                            && s("LOGINFAIL").equals(update.key().get("sk"))
                            && update.expressionAttributeValues().containsKey(":zero")) {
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
        run(body, false);
    }

    /** 이메일 로그인 스위치를 켠 상태(RPL-673). 응답·시간·로그 비교는 아이디 로그인과 같은 기준이다. */
    private void withEmailLogin(Body body) {
        run(body, true);
    }

    private void run(Body body, boolean emailLogin) {
        DynamoDbClient client = client();
        LazySecretKeyProvider.SecretFetcher fetcher = id -> {
            if (signingKeyFails && DevAiAuthFlowTest.SIGNING_SECRET.equals(id)) {
                throw new IllegalStateException("secret down");
            }
            return env.fetcher.fetch(id);
        };
        new WebApplicationContextRunner()
                .withUserConfiguration(Wiring.class)
                .withBean(DynamoDbClient.class, () -> client, definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> env.clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> env.timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> fetcher)
                .withPropertyValues(DevAiAuthFlowTest.BASE)
                .withPropertyValues("platform.identity.dev-ai-auth.ip-rate-limit.enabled=false")
                .withPropertyValues("PLATFORM_IDENTITY_DEVAIAUTH_EMAILLOGIN_ENABLED=" + emailLogin)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
                    body.run(DevMailboxes.services(context), mvc);
                });
    }

    static MockHttpServletResponse send(MockMvc mvc, String path, String json) throws Exception {
        return mvc.perform(post(path).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(json))
                .andReturn().getResponse();
    }

    private static Seen login(MockMvc mvc, String loginId, String password) throws Exception {
        return seen(send(mvc, DevAiAuthController.LOGIN,
                "{\"loginId\":\"" + loginId + "\",\"password\":\"" + password + "\"}"));
    }

    static Seen seen(MockHttpServletResponse response) throws Exception {
        Map<String, List<Object>> headers = new TreeMap<>();
        for (String name : response.getHeaderNames()) {
            headers.put(name, List.copyOf(response.getHeaderValues(name)));
        }
        return new Seen(response.getStatus(), response.getContentAsString(), headers);
    }

    private void setStatus(String loginId, String name, String value) {
        env.db.setAttribute(STATUS, Map.of("accountId", s(env.accountOf(loginId).toString())), name, s(value));
    }

    /** 실패 군별 로그인 ID와 비밀번호. */
    private Map<String, String[]> failureGroups(DevAiAuthServices services) {
        env.signupAndVerify(services, "wrong.dev", "wrong@example.com");
        services.signup().signup("pending.dev", "pending@example.com", PASSWORD, DevMailboxes.AGREED);
        services.signup().signup("repeat.dev", "wrong@example.com", PASSWORD, DevMailboxes.AGREED);
        for (String id : List.of("revoked", "suspended", "closing")) {
            env.signupAndVerify(services, id + ".dev", id + "@example.com");
        }
        setStatus("revoked.dev", "devAiAccess", "REVOKED");
        setStatus("suspended.dev", "accountStatus", "SUSPENDED");
        env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + env.accountOf("closing.dev")), "sk", s("REVOKE"),
                "createdAt", n(1)));
        Map<String, String[]> groups = new LinkedHashMap<>();
        groups.put("unknown", new String[] {"nobody.dev", PASSWORD});
        groups.put("wrong", new String[] {"wrong.dev", "wrong-password"});
        groups.put("pending", new String[] {"pending.dev", PASSWORD});
        groups.put("repeat", new String[] {"repeat.dev", PASSWORD});
        groups.put("revoked", new String[] {"revoked.dev", PASSWORD});
        groups.put("suspended", new String[] {"suspended.dev", PASSWORD});
        groups.put("closing", new String[] {"closing.dev", PASSWORD});
        return groups;
    }

    private static void assertCommonFailure(Seen seen) {
        assertThat(seen.status()).isEqualTo(401);
        assertThat(seen.body()).isEqualTo("{\"error\":\"UNAUTHENTICATED\"}");
        assertThat(seen.headers()).doesNotContainKeys("Set-Cookie", "Retry-After");
        assertThat(seen.headers().toString()).contains("no-store");
    }

    @Test
    void everyFailureHasTheSameResponseTimeAndCountBeforeAtAndAfterTheLimit() {
        with((services, mvc) -> {
            Map<String, String[]> groups = failureGroups(services);
            Seen expected = login(mvc, "baseline.dev", "wrong-password");
            assertCommonFailure(expected);
            env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("LOGINFAIL-ANON#")).toList()
                    .forEach(i -> env.db.remove(IDENTITY, Map.of("pk", i.get("pk"), "sk", i.get("sk"))));
            for (int attempt = 1; attempt <= 12; attempt++) {
                for (var group : groups.entrySet()) {
                    String as = group.getKey() + " #" + attempt;
                    long start = env.timing.now;
                    assertThat(login(mvc, group.getValue()[0], group.getValue()[1])).as(as).isEqualTo(expected);
                    assertThat(env.timing.now - start).as(as).isEqualTo(FLOOR_NANOS);
                }
                // 군마다 카운터 행이 하나씩이고 횟수와 잠금 시각이 모두 같다.
                List<Map<String, AttributeValue>> counters = env.db.items(IDENTITY).stream()
                        .filter(i -> i.get("sk").s().equals("LOGINFAIL")).toList();
                assertThat(counters).as("#" + attempt).hasSize(groups.size());
                String count = Integer.toString(Math.min(attempt, 10));
                assertThat(counters).as("#" + attempt).allSatisfy(i -> {
                    assertThat(i.get("failCount").n()).isEqualTo(count);
                    assertThat(i.get("lockedUntil").n().equals("0")).isEqualTo(!count.equals("10"));
                });
            }
        });
    }

    /** 정지되었거나 탈퇴한 계정도 틀린 비밀번호는 계정 실패 횟수에 센다. 상태는 비밀번호 판정 뒤에만 본다. */
    @Test
    void wrongPasswordsOnASuspendedOrWithdrawnAccountCountOnTheAccount() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "halted.dev", "halted@example.com");
            env.signupAndVerify(services, "withdrawn.dev", "withdrawn@example.com");
            setStatus("halted.dev", "accountStatus", "SUSPENDED");
            setStatus("withdrawn.dev", "accountStatus", "WITHDRAWN");
            for (String loginId : List.of("halted.dev", "withdrawn.dev")) {
                for (int attempt = 1; attempt <= 3; attempt++) {
                    assertCommonFailure(login(mvc, loginId, "wrong-password"));
                }
                UUID account = env.accountOf(loginId);
                assertThat(env.db.items(IDENTITY).stream()
                        .filter(i -> i.get("pk").s().equals("ACCT#" + account) && i.get("sk").s().equals("LOGINFAIL"))
                        .toList()).singleElement().satisfies(counter -> {
                    assertThat(counter.get("failCount").n()).isEqualTo("3");
                    assertThat(counter.get("lockedUntil").n()).isEqualTo("0");
                });
            }
        });
    }

    private static final String AGREED = ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"";

    @Test
    void signupResponsesAreUniform() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "owner.dev", "owner@example.com");
            Seen created = seen(send(mvc, DevAiAuthController.SIGNUP,
                    "{\"loginId\":\"fresh.dev\",\"email\":\"fresh@example.com\",\"password\":\"" + PASSWORD + "\"" + AGREED + "}"));
            Seen notCreated = seen(send(mvc, DevAiAuthController.SIGNUP,
                    "{\"loginId\":\"other.dev\",\"email\":\"owner@example.com\",\"password\":\"" + PASSWORD + "\"" + AGREED + "}"));
            assertThat(created.status()).isEqualTo(201);
            assertThat(notCreated).isEqualTo(created);
        });
    }

    @Test
    void aSuccessfulLoginIsNotDelayedAndResetsTheCount() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "good.dev", "good@example.com");
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < 9; i++) {
                    assertCommonFailure(login(mvc, "good.dev", "wrong-password"));
                }
                int sleeps = env.timing.sleeps;
                Seen ok = login(mvc, "good.dev", PASSWORD);
                assertThat(ok.status()).isEqualTo(200);
                assertThat(ok.body()).contains("accessToken");
                assertThat(ok.headers()).containsKey("Set-Cookie");
                assertThat(env.timing.sleeps).as("성공은 기다리지 않는다").isEqualTo(sleeps);
            }
        });
    }

    @Test
    void aFailedCountResetKeepsTheLoginAndTheCount() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "keep.dev", "keep@example.com");
            for (int i = 0; i < 3; i++) {
                assertCommonFailure(login(mvc, "keep.dev", "wrong-password"));
            }
            counterResetFails = true;
            Seen ok = login(mvc, "keep.dev", PASSWORD);
            assertThat(ok.status()).isEqualTo(200);
            assertThat(ok.body()).contains("accessToken");
            assertThat(ok.headers().get("Set-Cookie").toString()).contains("__Secure-devai_refresh=").doesNotContain("Max-Age=0");
            // 실패 3회와 이번 시도가 그대로 남는다.
            assertThat(failCount("keep.dev")).isEqualTo("4");

            counterResetFails = false;
            assertThat(login(mvc, "keep.dev", PASSWORD).status()).isEqualTo(200);
            assertThat(failCount("keep.dev")).isEqualTo("0");
        });
    }

    private String failCount(String loginId) {
        return env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + env.accountOf(loginId)), "sk", s("LOGINFAIL"))).get("failCount").n();
    }

    @Test
    void loginWorksRightAfterVerificationAndTheLimitStillEndsOnTime() {
        with((services, mvc) -> {
            services.signup().signup("new.dev", "new@example.com", PASSWORD, DevMailboxes.AGREED);
            assertCommonFailure(login(mvc, "new.dev", PASSWORD));
            verify(services, "new.dev", "new@example.com");
            assertThat(login(mvc, "new.dev", PASSWORD).status()).isEqualTo(200);

            // 인증 전에 제한 횟수를 다 쓴 계정은 인증 뒤에도 제한 시간이 끝나야 로그인된다.
            services.signup().signup("late.dev", "late@example.com", PASSWORD, DevMailboxes.AGREED);
            for (int i = 0; i < 10; i++) {
                assertCommonFailure(login(mvc, "late.dev", PASSWORD));
            }
            verify(services, "late.dev", "late@example.com");
            env.clock.now = env.clock.now.plusSeconds(899);
            assertCommonFailure(login(mvc, "late.dev", PASSWORD));
            env.clock.now = env.clock.now.plusSeconds(1);
            assertThat(login(mvc, "late.dev", PASSWORD).status()).isEqualTo(200);
        });
    }

    private static void verify(DevAiAuthServices services, String loginId, String email) {
        services.verification().request(loginId);
        assertThat(services.verification().confirm(loginId, DevMailboxes.of(services).peek(email).orElseThrow()))
                .isEqualTo(ConfirmOutcome.CONFIRMED);
    }

    @Test
    void openSessionAndRefreshKeepTheirOwnResults() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "sso.dev", "sso@example.com");
            UUID account = env.accountOf("sso.dev");
            var opened = services.session().openSession(account);
            assertThat(opened).isInstanceOf(DevAiSessionService.LoginSuccess.class);
            int sleeps = env.timing.sleeps;
            env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"), "createdAt", n(1)));
            assertThat(services.session().openSession(account)).isInstanceOf(DevAiSessionService.LoginNotGranted.class);
            assertThat(services.session().refresh(((DevAiSessionService.LoginSuccess) opened).refreshToken()))
                    .isInstanceOf(DevAiSessionService.RefreshNotGranted.class);
            assertThat(env.timing.sleeps).isEqualTo(sleeps);
        });
    }

    @Test
    void aStatusStoreOutageGivesEveryLoginTheSame503() {
        with((services, mvc) -> {
            Map<String, String[]> groups = failureGroups(services);
            statusReadsFail = true;
            assertSame503(mvc, groups);
        });
    }

    @Test
    void aSigningKeyOutageGivesEveryLoginTheSame503() {
        Map<String, String[]> groups = new LinkedHashMap<>();
        with((services, mvc) -> groups.putAll(failureGroups(services)));
        // 새 컨텍스트는 키를 아직 읽지 않았다.
        signingKeyFails = true;
        with((services, mvc) -> assertSame503(mvc, groups));
    }

    private void assertSame503(MockMvc mvc, Map<String, String[]> groups) throws Exception {
        Seen expected = login(mvc, "wrong.dev", PASSWORD);
        assertThat(expected.status()).isEqualTo(503);
        for (var group : groups.entrySet()) {
            assertThat(login(mvc, group.getValue()[0], group.getValue()[1])).as(group.getKey()).isEqualTo(expected);
        }
    }

    @Test
    void everyFailureLeavesTheSameSingleLogLineWithoutIdentifiers() {
        with((services, mvc) -> {
            Map<String, String[]> groups = failureGroups(services);
            Logger root = (Logger) LoggerFactory.getLogger("com.ranikunlabs");
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            logs.start();
            root.addAppender(logs);
            try {
                List<String> expected = null;
                for (var group : groups.entrySet()) {
                    logs.list.clear();
                    login(mvc, group.getValue()[0], group.getValue()[1]);
                    List<String> lines = logs.list.stream()
                            .map(e -> e.getLevel() + " " + e.getLoggerName() + " " + e.getFormattedMessage()).toList();
                    expected = expected == null ? lines : expected;
                    assertThat(lines).as(group.getKey()).hasSize(1).isEqualTo(expected);
                    assertThat(lines.get(0)).endsWith("Identity login failed");
                }
            } finally {
                root.detachAppender(logs);
            }
        });
    }

    /** 이메일 로그인 군(RPL-673). failureGroups로 만든 계정을 이메일로 다시 쓰고, 찾지 못한 이메일과 Google 전용을 더한다. */
    private Map<String, String[]> emailGroups(DevAiAuthServices services) {
        failureGroups(services);
        env.signupAndVerify(services, "good.dev", "good@example.com");
        env.signupAndVerify(services, "google.dev", "google@example.com");
        env.db.remove(IDENTITY, Map.of("pk", s("ACCT#" + env.accountOf("google.dev")), "sk", s("CRED#PASSWORD")));
        Map<String, String[]> groups = new LinkedHashMap<>();
        groups.put("unknown", new String[] {"nobody@example.com", PASSWORD});
        groups.put("wrong", new String[] {"wrong@example.com", "wrong-password"});
        groups.put("unverified", new String[] {"pending@example.com", PASSWORD});
        groups.put("google-only", new String[] {"google@example.com", PASSWORD});
        groups.put("revoked", new String[] {"revoked@example.com", PASSWORD});
        groups.put("suspended", new String[] {"suspended@example.com", PASSWORD});
        groups.put("closing", new String[] {"closing@example.com", PASSWORD});
        return groups;
    }

    @Test
    void emailFailuresHaveTheSameResponseTimeAndBodyAsIdFailures() {
        withEmailLogin((services, mvc) -> {
            Map<String, String[]> groups = emailGroups(services);
            Seen expected = login(mvc, "wrong.dev", "wrong-password");
            assertCommonFailure(expected);
            for (var group : groups.entrySet()) {
                long start = env.timing.now;
                assertThat(login(mvc, group.getValue()[0], group.getValue()[1])).as(group.getKey()).isEqualTo(expected);
                assertThat(env.timing.now - start).as(group.getKey()).isEqualTo(FLOOR_NANOS);
            }
            Seen ok = login(mvc, "good@example.com", PASSWORD);
            assertThat(ok.status()).isEqualTo(200);
            assertThat(ok.body()).contains("accessToken");
        });
    }

    @Test
    void emailLoginOutagesGiveTheSame503AsIdLogin() {
        withEmailLogin((services, mvc) -> {
            Map<String, String[]> groups = emailGroups(services);
            statusReadsFail = true;
            assertSame503(mvc, groups);
        });
    }

    @Test
    void emailLoginWithoutSigningKeyGivesTheSame503() {
        Map<String, String[]> groups = new LinkedHashMap<>();
        withEmailLogin((services, mvc) -> groups.putAll(emailGroups(services)));
        signingKeyFails = true;
        withEmailLogin((services, mvc) -> assertSame503(mvc, groups));
    }

    @Test
    void emailFailuresLeaveOnlyTheSameLogLineWithoutEmailOrPassword() {
        withEmailLogin((services, mvc) -> {
            Map<String, String[]> groups = emailGroups(services);
            Logger root = (Logger) LoggerFactory.getLogger("com.ranikunlabs");
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            logs.start();
            root.addAppender(logs);
            try {
                for (var group : groups.entrySet()) {
                    logs.list.clear();
                    login(mvc, group.getValue()[0], group.getValue()[1]);
                    List<String> lines = logs.list.stream()
                            .map(e -> e.getLevel() + " " + e.getLoggerName() + " " + e.getFormattedMessage()).toList();
                    assertThat(lines).as(group.getKey()).hasSize(1);
                    assertThat(lines.get(0)).as(group.getKey()).endsWith("Identity login failed")
                            .doesNotContain("@", "example.com", PASSWORD, "wrong-password");
                }
            } finally {
                root.detachAppender(logs);
            }
        });
    }
}
