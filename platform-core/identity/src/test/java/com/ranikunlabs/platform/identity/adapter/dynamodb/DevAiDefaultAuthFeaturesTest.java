package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.jayway.jsonpath.JsonPath;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiPasswordResetConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.DevPasswordResetMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiGoogleController;
import com.ranikunlabs.platform.identity.adapter.http.DevAiGoogleSignupController;
import com.ranikunlabs.platform.identity.adapter.http.DevAiPasswordResetHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiRefreshCookie;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 기본 기능(이메일 로그인, 이메일 가입, 비밀번호 재설정)은 Dev AI 인증이 켜져 있으면 스위치 없이 제공된다(RPL-673).
 * 예전 스위치의 환경 변수가 어떤 값으로 남아 있어도 결과가 같아야 한다. 실제 필터 체인을 거친 응답으로 확인한다.
 */
@ExtendWith(OutputCaptureExtension.class)
class DevAiDefaultAuthFeaturesTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String PREFIX = "PLATFORM_IDENTITY_DEVAIAUTH_";
    private static final List<String> RETIRED = List.of("EMAILLOGIN_ENABLED", "EMAILSIGNUP_ENABLED", "PASSWORDRESET_ENABLED");
    private static final String LIMIT = "PASSWORDRESET_DAILYMAILLIMIT";
    private static final String FE_ORIGIN = "platform.identity.dev-ai.fe-origin=";
    private static final String SIGNUP_CLOSED = "platform.identity.dev-ai-auth.signup-enabled=false";
    private static final String CONSENT = ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"}";
    private static final String EMAIL = "mina@example.com";
    private static final String OLD = "correct-horse";
    private static final String NEW = "another-horse";

    private final DevAiAuthFlowTest.Env env = new DevAiAuthFlowTest.Env();

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({DevAiAuthConfiguration.class, DevAiPasswordResetConfiguration.class,
            DevAiAuthHttpConfiguration.class, DevAiPasswordResetHttpConfiguration.class})
    static class Wiring {
    }

    private interface Body {
        void run(App app) throws Exception;
    }

    /** @param variables 배포와 같은 환경 변수(접두사 제외). 값은 빈 문자열일 수 있다. */
    private WebApplicationContextRunner runner(Map<String, String> variables, String... properties) {
        Map<String, Object> source = new HashMap<>();
        variables.forEach((name, value) -> source.put(PREFIX + name, value));
        return new WebApplicationContextRunner()
                .withInitializer(context -> {
                    context.getEnvironment().getPropertySources()
                            .addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", source));
                    ConfigurationPropertySources.attach(context.getEnvironment());
                })
                .withUserConfiguration(Wiring.class)
                .withBean(DynamoDbClient.class, () -> env.db, definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> env.clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> env.timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> env.fetcher)
                .withPropertyValues(DevAiAuthFlowTest.BASE)
                .withPropertyValues("platform.identity.dev-ai-auth.ip-rate-limit.enabled=false")
                .withPropertyValues(properties);
    }

    private void with(Map<String, String> variables, Body body, String... properties) {
        runner(variables, properties).run(context -> {
            assertThat(context).hasNotFailed();
            try {
                body.run(new App((WebApplicationContext) context.getSourceApplicationContext()));
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    private static final class App {
        final WebApplicationContext context;
        final MockMvc mvc;

        App(WebApplicationContext context) {
            this.context = context;
            this.mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
        }

        MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
            return mvc.perform(request).andReturn().getResponse();
        }

        MockHttpServletResponse json(String path, String body) throws Exception {
            return send(post(path).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(body));
        }

        MockHttpServletResponse login(String id, String password) throws Exception {
            return json(DevAiAuthController.LOGIN, "{\"loginId\":\"" + id + "\",\"password\":\"" + password + "\"}");
        }

        MockHttpServletResponse signup(String email) throws Exception {
            return json(DevAiAuthController.SIGNUP, "{\"email\":\"" + email + "\",\"password\":\"" + OLD + "\"" + CONSENT);
        }

        MockHttpServletResponse requestReset(String email) throws Exception {
            return json("/api/v1/auth/dev-ai/password-reset/request", "{\"email\":\"" + email + "\"}");
        }

        MockHttpServletResponse confirmReset(String email, String code) throws Exception {
            return json("/api/v1/auth/dev-ai/password-reset/confirm",
                    "{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"newPassword\":\"" + NEW + "\"}");
        }

        String verificationCode(String email) {
            return DevMailboxes.of(DevMailboxes.services(context)).peek(email).orElseThrow();
        }

        /** 이메일만으로 가입하고 인증까지 마친다. */
        void signupAndVerify(String email) throws Exception {
            var created = signup(email);
            assertThat(created.getStatus()).isEqualTo(201);
            String marker = JsonPath.read(created.getContentAsString(), "$.signupMarker");
            String marked = "{\"email\":\"" + email + "\",\"signupMarker\":\"" + marker + "\"";
            assertThat(json(DevAiAuthController.VERIFY_REQUEST, marked + "}").getStatus()).isEqualTo(202);
            assertThat(json(DevAiAuthController.VERIFY_CONFIRM, marked + ",\"code\":\"" + verificationCode(email) + "\"}").getStatus())
                    .isEqualTo(200);
        }

        void assertRefreshes(MockHttpServletResponse login) throws Exception {
            assertThat(login.getStatus()).isEqualTo(200);
            assertThat(send(post(DevAiAuthController.REFRESH).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                    .content("{}").cookie(login.getCookie(DevAiRefreshCookie.NAME))).getStatus()).isEqualTo(200);
        }

        void assertResets(String email) throws Exception {
            assertThat(requestReset(email).getStatus()).isEqualTo(202);
            String code = context.getBean(DevPasswordResetMailbox.class).sentTo(email).getLast().code();
            assertThat(confirmReset(email, code).getStatus()).isEqualTo(200);
        }
    }

    /** 예전 스위치 셋을 같은 값으로 남긴 환경. null이면 변수가 없다. */
    private static Map<String, String> leftover(String value) {
        Map<String, String> variables = new HashMap<>();
        variables.put(LIMIT, "100");
        if (value != null) {
            RETIRED.forEach(name -> variables.put(name, value));
        }
        return variables;
    }

    // ---- 기본 기능 ------------------------------------------------------------------

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "", "off"})
    void signupLoginRefreshAndResetWorkWhateverIsLeftInTheRetiredSwitches(String value) {
        with(leftover(value), app -> {
            app.signupAndVerify(EMAIL);
            app.assertRefreshes(app.login(EMAIL, OLD));
            app.assertResets(EMAIL);
            env.clock.now = env.clock.now.plusSeconds(60);
            assertThat(app.login(EMAIL, OLD).getStatus()).isEqualTo(401);
            app.assertRefreshes(app.login(EMAIL, NEW));
        });
    }

    /** 셋이 서로 다른 값이어도 기동하고 동작이 같다. */
    @Test
    void mixedLeftoverValuesDoNotMatter() {
        Map<String, String> variables = new HashMap<>(Map.of(LIMIT, "100", "EMAILSIGNUP_ENABLED", "true",
                "EMAILLOGIN_ENABLED", "false", "PASSWORDRESET_ENABLED", ""));
        with(variables, app -> {
            app.signupAndVerify(EMAIL);
            app.assertRefreshes(app.login(EMAIL, OLD));
            app.assertResets(EMAIL);
        });
    }

    /** 아이디를 정해 가입한 기존 이용자는 아이디로도 이메일로도 로그인하고, 예전 화면의 가입도 그대로 받는다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false"})
    void theLoginIdWayStaysTheSame(String value) {
        with(leftover(value), app -> {
            var services = DevMailboxes.services(app.context);
            env.signupAndVerify(services, "mina.dev", EMAIL);
            app.assertRefreshes(app.login("mina.dev", OLD));
            app.assertRefreshes(app.login(EMAIL, OLD));
            var old = app.json(DevAiAuthController.SIGNUP,
                    "{\"loginId\":\"new.dev\",\"email\":\"new@example.com\",\"password\":\"" + OLD + "\"" + CONSENT);
            assertThat(old.getStatus()).isEqualTo(201);
            assertThat(old.getContentAsString()).isEqualTo("{\"status\":\"verification_required\"}");
        });
    }

    /** 신규 가입 중지는 그대로 남는다. 새 가입만 닫히고 기존 이용자의 로그인·갱신·재설정은 계속된다. */
    @Test
    void closingSignupStopsOnlyNewAccounts() {
        with(leftover(null), app -> app.signupAndVerify(EMAIL));
        with(leftover("true"), app -> {
            int before = env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS);
            var refused = app.signup("new@example.com");
            assertThat(refused.getStatus()).isEqualTo(503);
            assertThat(refused.getContentAsString()).isEqualTo("{\"error\":\"temporarily_unavailable\"}");
            assertThat(env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS)).isEqualTo(before);
            app.assertRefreshes(app.login(EMAIL, OLD));
            app.assertResets(EMAIL);
        }, SIGNUP_CLOSED);
    }

    // ---- 재설정 메일 한도 --------------------------------------------------------------

    /** 한도나 대기 시간이 쓸 수 없는 값이면 재설정만 닫힌다. 로그인과 가입은 살아 있고 원인이 로그에 남는다. */
    @ParameterizedTest
    @ValueSource(strings = {"", LIMIT + "=", LIMIT + "=0", LIMIT + "=-1", LIMIT + "=many",
            "PASSWORDRESET_MAILTIMEOUTMILLIS=0", "PASSWORDRESET_MAILTIMEOUTMILLIS=1000", "PASSWORDRESET_MAILTIMEOUTMILLIS=soon"})
    void unusableResetSettingsCloseOnlyTheReset(String setting, CapturedOutput output) {
        Map<String, String> variables = new HashMap<>();
        if (!setting.isEmpty()) {
            if (!setting.startsWith(LIMIT)) {
                variables.put(LIMIT, "100");
            }
            variables.put(setting.substring(0, setting.indexOf('=')), setting.substring(setting.indexOf('=') + 1));
        }
        with(variables, app -> {
            app.signupAndVerify(EMAIL);
            app.assertRefreshes(app.login(EMAIL, OLD));
            int before = env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS);
            assertThat(app.requestReset(EMAIL).getStatus()).isEqualTo(404);
            assertThat(app.confirmReset(EMAIL, "123456").getStatus()).isEqualTo(404);
            assertThat(env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS)).isEqualTo(before);
            assertThat(app.login(EMAIL, OLD).getStatus()).isEqualTo(200);
        });
        assertThat(output.getAll()).containsOnlyOnce("PASSWORD_RESET_CLOSED");
    }

    @Test
    void usableResetSettingsLogNothingAboutClosing(CapturedOutput output) {
        with(leftover("false"), app -> assertThat(app.requestReset(EMAIL).getStatus()).isEqualTo(202));
        assertThat(output.getAll()).doesNotContain("PASSWORD_RESET_CLOSED");
    }

    // ---- Google 중단 -----------------------------------------------------------------

    /** 시작 주소는 웹의 완료 화면으로 돌아간다. 주소는 설정에서만 오고, 요청 값은 하나도 실리지 않는다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"false"})
    void googleStartReturnsToTheWebWhileGoogleIsOff(String google) {
        Map<String, String> variables = leftover(null);
        if (google != null) {
            variables.put("GOOGLE_ENABLED", google);
        }
        with(variables, app -> {
            for (var request : List.of(
                    get(DevAiGoogleController.START),
                    get(DevAiGoogleController.START).param("clientId", "client-42").param("interactionUid", "uid-1")
                            .param("bindingHash", "a".repeat(64)).param("scope", "read"),
                    get(DevAiGoogleController.START).param("redirect_uri", "https://evil.example.test")
                            .header("Referer", "https://evil.example.test/")
                            .header("X-Forwarded-Host", "evil.example.test"))) {
                var response = app.send(request);
                assertThat(response.getStatus()).isEqualTo(302);
                assertThat(response.getHeader("Location")).isEqualTo(ORIGIN + "/login/google/complete?error=general_error");
                assertThat(response.getHeaders("Set-Cookie")).isEmpty();
                assertThat(response.getHeader("Cache-Control")).contains("no-store");
                assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
            }
            // 다른 Origin을 밝힌 요청은 지금처럼 CORS 검사가 먼저 거부한다. 최상위 이동에는 Origin이 없다.
            var foreign = app.send(get(DevAiGoogleController.START).header("Origin", "https://evil.example.test"));
            assertThat(foreign.getStatus()).isEqualTo(403);
            assertThat(foreign.getHeader("Location")).isNull();
            assertThat(env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS)).isZero();
        }, FE_ORIGIN + ORIGIN);
    }

    @Test
    void theOtherGooglePathsStayClosedAndWriteNothingWhileGoogleIsOff() {
        with(leftover(null), app -> {
            for (var request : List.of(
                    get(DevAiGoogleController.CALLBACK).param("code", "c").param("state", "s"),
                    get(DevAiGoogleController.CALLBACK).param("error", "access_denied"),
                    get(DevAiGoogleSignupController.VIEW).header("Origin", ORIGIN),
                    post(DevAiGoogleSignupController.CONFIRM).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"),
                    post(DevAiGoogleSignupController.DISCONNECT_ACCESS).header("Origin", ORIGIN)
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))) {
                var response = app.send(request);
                assertThat(response.getStatus()).isEqualTo(404);
                assertThat(response.getHeaders("Set-Cookie")).isEmpty();
            }
            assertThat(env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS)).isZero();
        }, FE_ORIGIN + ORIGIN);
    }

    /** 돌아갈 웹 주소가 정해지지 않았으면 이동시키지 않는다. 기동과 나머지 기능은 그대로다. */
    @ParameterizedTest
    @ValueSource(strings = {"", "*", "https://*.example.test"})
    void withoutAnApprovedWebAddressGoogleStartIsNotFound(String feOrigin) {
        with(leftover(null), app -> {
            var response = app.send(get(DevAiGoogleController.START));
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getHeader("Location")).isNull();
            app.signupAndVerify(EMAIL);
            app.assertRefreshes(app.login(EMAIL, OLD));
        }, FE_ORIGIN + feOrigin);
    }

    /** Google을 켜면 시작 주소는 지금처럼 Google로 간다(중단용 응답과 겹치지 않는다). */
    @Test
    void googleStartGoesToGoogleWhileGoogleIsOn() {
        Map<String, String> variables = leftover(null);
        variables.putAll(Map.of("GOOGLE_ENABLED", "true", "GOOGLE_CLIENTID", "google-client", "GOOGLE_CLIENTSECRETID", "secret/google",
                "GOOGLE_REDIRECTURI", "https://api.example.test/callback", "DISCONNECTAUDIENCE", "devai-identity-disconnect"));
        with(variables, app -> {
            var response = app.send(get(DevAiGoogleController.START));
            assertThat(response.getStatus()).isEqualTo(302);
            assertThat(response.getHeader("Location")).startsWith("https://accounts.google.com/");
        }, FE_ORIGIN + ORIGIN);
    }

    // ---- Dev AI 인증을 쓰지 않는 구성 ----------------------------------------------------

    /** 전체 스위치가 꺼져 있으면 예전 스위치가 남아 있어도 아무것도 생기지 않는다. */
    @Test
    void nothingExistsWhileDevAiAuthIsOff() {
        runner(leftover("true"), "platform.identity.dev-ai-auth.enabled=false", FE_ORIGIN + ORIGIN).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeanDefinitionNames()).noneMatch(name -> !name.contains(".")
                    && (name.startsWith("devAi") || name.startsWith("google") || name.equals("passwordResetMailer")));
        });
    }
}
