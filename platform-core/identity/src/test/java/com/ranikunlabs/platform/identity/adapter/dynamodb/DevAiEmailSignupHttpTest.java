package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.DevVerificationMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiLoginFailureUniformityTest.Seen;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.FLOOR_NANOS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static org.assertj.core.api.Assertions.assertThat;

/** 아이디 없는 가입과 그 인증을 실제 HTTP 응답과 저장된 행으로 확인한다(RPL-673). */
class DevAiEmailSignupHttpTest {

    private static final String EMAIL = "mina@example.com";
    private static final String PASSWORD = "correct-horse";
    private static final String CONSENT = ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"}";

    private interface Body {
        void run(Http http) throws Exception;
    }

    private final Env env = new Env();

    /** 스위치가 켜진 서버. */
    private void withOn(Body body) {
        with(body, DevAiEmailSignupSwitchTest.SIGNUP_ON, DevAiEmailSignupSwitchTest.LOGIN_ON);
    }

    private void with(Body body, String... properties) {
        new WebApplicationContextRunner()
                .withUserConfiguration(DevAiLoginFailureUniformityTest.Wiring.class)
                .withBean(DynamoDbClient.class, () -> env.db, definition -> definition.setDestroyMethodName(""))
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> env.clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> env.timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> env.fetcher)
                .withPropertyValues(DevAiAuthFlowTest.BASE)
                .withPropertyValues("platform.identity.dev-ai-auth.ip-rate-limit.enabled=false")
                .withPropertyValues(properties)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
                    body.run(new Http(DevMailboxes.services(context), mvc));
                });
    }

    /** 화면이 보내는 요청. 모든 응답은 같은 최소 시간 뒤에 나온다. */
    private final class Http {
        final DevAiAuthServices services;
        final MockMvc mvc;
        final DevVerificationMailbox mail;

        Http(DevAiAuthServices services, MockMvc mvc) {
            this.services = services;
            this.mvc = mvc;
            this.mail = DevMailboxes.of(services);
        }

        Seen send(String path, String json) throws Exception {
            return DevAiLoginFailureUniformityTest.seen(DevAiLoginFailureUniformityTest.send(mvc, path, json));
        }

        Seen timed(String path, String json) throws Exception {
            long start = env.timing.now;
            Seen seen = send(path, json);
            assertThat(env.timing.now - start).as(path).isEqualTo(FLOOR_NANOS);
            return seen;
        }

        Seen signup(String email, String password) throws Exception {
            return timed(DevAiAuthController.SIGNUP, "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"" + CONSENT);
        }

        /** 가입하고 표식을 받는다. */
        String marker(String email, String password) throws Exception {
            Seen seen = signup(email, password);
            assertThat(seen.status()).isEqualTo(201);
            return JsonPath.read(seen.body(), "$.signupMarker");
        }
    }

    private List<Map<String, AttributeValue>> rows(String sk) {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().equals(sk)).toList();
    }

    private Map<String, AttributeValue> loginRow() {
        var rows = env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("LOGIN#")).toList();
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    // ---- 가입 ----------------------------------------------------------------------

    @Test
    void aSignupStoresOnlyTheMarkerHashAndExpiryAndKeepsTheLoginIdInside() {
        Logger root = (Logger) LoggerFactory.getLogger("com.ranikunlabs");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        try {
            withOn(http -> {
                Seen seen = http.signup(EMAIL, PASSWORD);
                String marker = JsonPath.read(seen.body(), "$.signupMarker");
                assertThat(DevAiSignupMarker.wellFormed(marker)).isTrue();

                assertThat(rows("SIGNUPMARKER")).hasSize(1);
                var row = rows("SIGNUPMARKER").get(0);
                assertThat(row).containsOnlyKeys("pk", "sk", "markerHash", "expiresAt");
                assertThat(row.get("markerHash").s()).isEqualTo(DevAiSignupMarker.hash(marker));
                var lock = env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("EMAIL#")).findFirst().orElseThrow();
                assertThat(row.get("expiresAt")).as("인증 대기 기한과 같다").isEqualTo(lock.get("pendingExpiresAt"));

                String loginId = loginRow().get("pk").s().substring("LOGIN#".length());
                assertThat(loginId).matches("[a-z0-9]{16}");
                assertThat(loginRow().get("serverIssued").bool()).isTrue();
                assertThat(seen.body() + seen.headers()).doesNotContain(loginId);
                assertThat(env.db.allStringValues()).noneMatch(value -> value.contains(marker));
                assertThat(logs.list).allSatisfy(event ->
                        assertThat(event.getFormattedMessage()).doesNotContain(marker, loginId, EMAIL));
            });
        } finally {
            root.detachAppender(logs);
        }
    }

    @Test
    void aRepeatedSignupLooksTheSameAndStoresNothing() {
        withOn(http -> {
            Seen first = http.signup(EMAIL, PASSWORD);
            var before = env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList();
            Seen second = http.signup(EMAIL, "another-horse");

            String firstMarker = JsonPath.read(first.body(), "$.signupMarker");
            String secondMarker = JsonPath.read(second.body(), "$.signupMarker");
            assertThat(secondMarker).isNotEqualTo(firstMarker).hasSameSizeAs(firstMarker);
            assertThat(DevAiSignupMarker.wellFormed(secondMarker)).isTrue();
            assertThat(new Seen(second.status(), second.body().replace(secondMarker, firstMarker), second.headers())).isEqualTo(first);

            assertThat(env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList())
                    .containsExactlyInAnyOrderElementsOf(before);
            assertThat(http.mail.noticeCount(EMAIL)).isEqualTo(1);
        });
    }

    @Test
    void aSignupWithALoginIdIsUnchangedWhileTheSwitchIsOn() {
        withOn(http -> {
            Seen seen = http.timed(DevAiAuthController.SIGNUP,
                    "{\"loginId\":\"mina.dev\",\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"" + CONSENT);
            assertThat(seen.status()).isEqualTo(201);
            assertThat(seen.body()).isEqualTo("{\"status\":\"verification_required\"}");
            assertThat(rows("SIGNUPMARKER")).isEmpty();
            assertThat(loginRow()).containsOnlyKeys("pk", "sk", "accountId");
        });
    }

    @Test
    void malformedSignupsAreRefusedAsBefore() {
        withOn(http -> {
            for (String json : List.of(
                    "{\"loginId\":null,\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"" + CONSENT,
                    "{\"email\":\"" + EMAIL + "\"" + CONSENT,
                    "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\",\"extra\":\"x\"" + CONSENT,
                    "{\"email\":\"no-at-sign\",\"password\":\"" + PASSWORD + "\"" + CONSENT,
                    "{\"email\":\"" + EMAIL + "\",\"password\":\"short\"" + CONSENT)) {
                Seen seen = http.send(DevAiAuthController.SIGNUP, json);
                assertThat(seen.status()).as(json).isEqualTo(400);
                assertThat(seen.body()).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");
            }
            Seen noConsent = http.send(DevAiAuthController.SIGNUP, "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD
                    + "\",\"ageConfirmed\":true,\"termsAgreed\":false,\"termsVersion\":\"1.0\"}");
            assertThat(noConsent.body()).isEqualTo("{\"error\":\"SIGNUP_CONSENT_REQUIRED\"}");
            assertThat(env.db.itemCount(IDENTITY) + env.db.itemCount(STATUS)).isZero();
        });
    }

    @Test
    void aSignupWithoutALoginIdIsStillRefusedWhileTheSwitchIsOff() {
        with(http -> {
            Seen seen = http.send(DevAiAuthController.SIGNUP, "{\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"" + CONSENT);
            assertThat(seen.status()).isEqualTo(400);
            assertThat(seen.body()).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");
            assertThat(env.db.itemCount(IDENTITY)).isZero();
        }, DevAiEmailSignupSwitchTest.LOGIN_ON);
    }
}
