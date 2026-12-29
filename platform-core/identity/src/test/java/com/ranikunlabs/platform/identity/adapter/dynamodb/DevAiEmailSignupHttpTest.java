package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.DevVerificationMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiLoginFailureUniformityTest.Seen;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    /** 읽기를 실패시킬 행. pk 접두사나 sk 이름이다. */
    private String unreadable;

    private DynamoDbClient client() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (unreadable != null && args != null && args[0] instanceof GetItemRequest get && get.key().containsKey("sk")
                            && (get.key().get("pk").s().startsWith(unreadable) || get.key().get("sk").s().equals(unreadable))) {
                        throw InMemoryDynamoDb.sdkFailure("store down");
                    }
                    try {
                        return method.invoke(env.db, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    /** 스위치가 켜진 서버. */
    private void withOn(Body body) {
        with(body, DevAiEmailSignupSwitchTest.SIGNUP_ON, DevAiEmailSignupSwitchTest.LOGIN_ON);
    }

    private void with(Body body, String... properties) {
        DynamoDbClient client = client();
        new WebApplicationContextRunner()
                .withUserConfiguration(DevAiLoginFailureUniformityTest.Wiring.class)
                .withBean(DynamoDbClient.class, () -> client, definition -> definition.setDestroyMethodName(""))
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

        void signupWithLoginId(String loginId, String email, String password) throws Exception {
            assertThat(send(DevAiAuthController.SIGNUP, "{\"loginId\":\"" + loginId + "\",\"email\":\"" + email + "\",\"password\":\""
                    + password + "\"" + CONSENT).status()).isEqualTo(201);
        }

        Seen login(String id, String password) throws Exception {
            return send(DevAiAuthController.LOGIN, "{\"loginId\":\"" + id + "\",\"password\":\"" + password + "\"}");
        }

        Seen request(String email, String marker) throws Exception {
            return timed(DevAiAuthController.VERIFY_REQUEST, marked(email, marker) + "}");
        }

        Seen confirm(String email, String marker, String code) throws Exception {
            return timed(DevAiAuthController.VERIFY_CONFIRM, marked(email, marker) + ",\"code\":\"" + code + "\"}");
        }

        String code(String email) {
            return mail.peek(email).orElseThrow();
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

    /** 구글로만 가입한 계정의 이메일로 가입해도 새 가입과 같은 응답이고, 계정·비밀번호·연결이 생기지 않는다. */
    @Test
    void anEmailSignupOnAGoogleOnlyAccountLooksNewAndLinksNothing() {
        withOn(http -> {
            UUID google = UUID.randomUUID();
            var keyer = new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex(DevAiAuthFlowTest.EMAIL_SECRET, "k1", id -> env.emailKey));
            GoogleSignups.confirm(env.db, IDENTITY, STATUS, new DynamoGoogleAccountAdapter(env.db, IDENTITY, STATUS, env.clock, keyer, 0, true),
                    "google-sub-mina", EMAIL, google, env.clock.instant().getEpochSecond());
            assertThat(env.db.items(IDENTITY)).anySatisfy(i -> {
                assertThat(i.get("pk").s()).isEqualTo("EMAIL#" + keyer.indexKey(EMAIL));
                assertThat(i.get("accountId").s()).isEqualTo(google.toString());
            });

            Seen fresh = http.signup("fresh@example.com", PASSWORD);
            var before = env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList();
            var statusBefore = env.db.items(STATUS);

            Seen seen = http.signup(EMAIL, "another-horse");
            String marker = JsonPath.read(seen.body(), "$.signupMarker");
            String freshMarker = JsonPath.read(fresh.body(), "$.signupMarker");
            assertThat(new Seen(seen.status(), seen.body().replace(marker, "M"), seen.headers()))
                    .isEqualTo(new Seen(fresh.status(), fresh.body().replace(freshMarker, "M"), fresh.headers()));

            assertThat(env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList())
                    .as("표식도 새 계정도 저장되지 않는다").containsExactlyInAnyOrderElementsOf(before);
            assertThat(env.db.items(STATUS)).containsExactlyInAnyOrderElementsOf(statusBefore);
            assertThat(env.db.items(IDENTITY)).noneMatch(i -> i.get("sk").s().equals("CRED#PASSWORD")
                    && i.get("pk").s().equals("ACCT#" + google));
            assertThat(http.mail.noticeCount(EMAIL)).isEqualTo(1);
            assertLogin(http, EMAIL, null, PASSWORD, "another-horse");
        });
    }

    /** 탈퇴한 계정의 이메일로 가입해도 새 계정 기록이 생기지 않고, 응답은 새 가입과 같다. */
    @Test
    void anEmailSignupOnAWithdrawnAccountCreatesNothingAndLooksNew() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            http.request(EMAIL, marker);
            assertThat(http.confirm(EMAIL, marker, http.code(EMAIL)).status()).isEqualTo(200);
            AttributeValue withdrawn = loginRow().get("accountId");
            env.db.setAttribute(STATUS, Map.of("accountId", withdrawn), "accountStatus", DevAiAuthFlowTest.s("WITHDRAWN"));
            Seen fresh = http.signup("fresh@example.com", PASSWORD);
            var before = env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList();
            var statusBefore = env.db.items(STATUS);

            Seen seen = http.signup(EMAIL, "another-horse");
            String withdrawnMarker = JsonPath.read(seen.body(), "$.signupMarker");
            String freshMarker = JsonPath.read(fresh.body(), "$.signupMarker");
            assertThat(new Seen(seen.status(), seen.body().replace(withdrawnMarker, "M"), seen.headers()))
                    .isEqualTo(new Seen(fresh.status(), fresh.body().replace(freshMarker, "M"), fresh.headers()));

            assertThat(env.db.items(IDENTITY).stream().filter(i -> !i.get("sk").s().endsWith("SENDS")).toList())
                    .as("새 계정과 표식이 생기지 않는다").containsExactlyInAnyOrderElementsOf(before);
            assertThat(env.db.items(STATUS)).containsExactlyInAnyOrderElementsOf(statusBefore);
            assertThat(env.db.item(STATUS, Map.of("accountId", withdrawn)).get("accountStatus").s()).isEqualTo("WITHDRAWN");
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

    // ---- 인증 ----------------------------------------------------------------------

    @Test
    void theSignupMarkerAndTheMailedCodeTogetherActivateTheAccount() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            Seen requested = http.request(" Mina@Example.com ", marker);
            assertThat(requested.status()).isEqualTo(202);
            assertThat(requested.body()).isEqualTo("{\"status\":\"accepted\"}");
            assertThat(http.confirm(EMAIL, marker, wrong(http.code(EMAIL))).status()).as("표식만으로는 안 된다").isEqualTo(400);
            assertThat(status()).isEqualTo("INACTIVE");

            Seen confirmed = http.confirm(EMAIL, marker, http.code(EMAIL));
            assertThat(confirmed.status()).isEqualTo(200);
            assertThat(confirmed.body()).isEqualTo("{\"status\":\"verified\"}");
            assertThat(status()).isEqualTo("ACTIVE");
            assertThat(rows("SIGNUPMARKER")).singleElement().satisfies(row -> {
                assertThat(row).as("해시와 만료 시각이 남지 않는다").containsOnlyKeys("pk", "sk", "ttl");
                assertThat(Long.parseLong(row.get("ttl").n())).isLessThanOrEqualTo(env.clock.now.getEpochSecond());
            });
            assertThat(loginRow().get("serverIssued").bool()).as("서버가 만든 아이디 표시는 남는다").isTrue();
            assertThat(http.confirm(EMAIL, marker, http.code(EMAIL)).status()).isEqualTo(400);
        });
    }

    /** 자격을 이미 가진 계정처럼 거래의 항목 수가 다른 경우에도 표식을 비운다. */
    @Test
    void theMarkerIsClearedAlsoWhenAccessIsNotGranted() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            http.request(EMAIL, marker);
            env.db.setAttribute(STATUS, Map.of("accountId", loginRow().get("accountId")), "devAiAccess", DevAiAuthFlowTest.s("REVOKED"));
            assertThat(http.confirm(EMAIL, marker, http.code(EMAIL)).status()).isEqualTo(200);
            assertThat(rows("SIGNUPMARKER").get(0)).doesNotContainKeys("markerHash", "expiresAt");
        });
    }

    @Test
    void verificationFinishesOnlyFromTheRequestThatStartedTheSignup() {
        withOn(http -> {
            String first = http.marker(EMAIL, "first-password");
            String second = http.marker(EMAIL, "second-password");
            assertThat(http.request(EMAIL, second).status()).isEqualTo(202);
            assertThat(http.mail.sentCount(EMAIL)).isZero();
            http.request(EMAIL, first);
            assertThat(http.confirm(EMAIL, second, http.code(EMAIL)).status()).isEqualTo(400);

            assertThat(status()).isEqualTo("INACTIVE");
            String loginId = loginRow().get("pk").s().substring("LOGIN#".length());
            for (String password : List.of("first-password", "second-password")) {
                assertThat(http.services.session().login(loginId, password))
                        .isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
            }
            assertThat(http.confirm(EMAIL, first, http.code(EMAIL)).status()).isEqualTo(200);
        });
    }

    @Test
    void aMarkerThatDoesNotMatchLooksTheSameAsAnyOtherAndChangesNothing() {
        withOn(http -> {
            String expired = http.marker("late@example.com", PASSWORD);
            env.clock.now = env.clock.now.plusSeconds(86_400);
            String verified = http.marker("done@example.com", PASSWORD);
            http.request("done@example.com", verified);
            http.confirm("done@example.com", verified, http.code("done@example.com"));
            String mine = http.marker(EMAIL, PASSWORD);
            String repeated = http.marker(EMAIL, PASSWORD);
            http.request(EMAIL, mine);
            String code = http.code(EMAIL);
            env.clock.now = env.clock.now.plusSeconds(5);

            var before = env.db.items(IDENTITY);
            Seen requested = http.request("nobody@example.com", DevAiSignupMarker.issue());
            Seen confirmed = http.confirm("nobody@example.com", DevAiSignupMarker.issue(), code);
            assertThat(requested.status()).isEqualTo(202);
            assertThat(confirmed.status()).isEqualTo(400);
            for (int round = 0; round < 4; round++) {
                for (var pair : List.of(
                        Map.entry(EMAIL, repeated), Map.entry(EMAIL, DevAiSignupMarker.issue()), Map.entry(EMAIL, verified),
                        Map.entry("late@example.com", expired), Map.entry("done@example.com", verified),
                        Map.entry("nobody@example.com", mine))) {
                    assertThat(http.request(pair.getKey(), pair.getValue())).as(pair.getKey()).isEqualTo(requested);
                    assertThat(http.confirm(pair.getKey(), pair.getValue(), code)).as(pair.getKey()).isEqualTo(confirmed);
                }
            }
            assertThat(env.db.items(IDENTITY)).as("시도·발송 횟수와 코드가 그대로다").containsExactlyInAnyOrderElementsOf(before);
            assertThat(http.mail.sentCount(EMAIL)).isEqualTo(1);
            // 맞는 표식의 요청도 밖에서는 같은 모양이고, 기존 코드는 계속 쓸 수 있다.
            assertThat(http.confirm(EMAIL, mine, wrong(code))).isEqualTo(confirmed);
            assertThat(http.confirm(EMAIL, mine, code).status()).isEqualTo(200);
        });
    }

    @Test
    void theMarkerExpiresWithThePendingWindow() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            env.clock.now = env.clock.now.plusSeconds(86_399);
            http.request(EMAIL, marker);
            assertThat(http.mail.sentCount(EMAIL)).isEqualTo(1);
            env.clock.now = env.clock.now.plusSeconds(1);
            assertThat(http.confirm(EMAIL, marker, http.code(EMAIL)).status()).isEqualTo(400);
            assertThat(status()).isEqualTo("INACTIVE");
        });
    }

    @Test
    void missingOrMalformedMarkersAreRefusedForEveryEmail() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            for (String email : List.of(EMAIL, "nobody@example.com")) {
                for (String fields : List.of(
                        "\"email\":\"" + email + "\"",
                        "\"email\":\"" + email + "\",\"signupMarker\":\"\"",
                        "\"email\":\"" + email + "\",\"signupMarker\":\"" + marker + "A\"",
                        "\"email\":\"" + email + "\",\"signupMarker\":null",
                        "\"loginId\":\"mina.dev\",\"email\":\"" + email + "\",\"signupMarker\":\"" + marker + "\"")) {
                    for (Seen seen : List.of(http.send(DevAiAuthController.VERIFY_REQUEST, "{" + fields + "}"),
                            http.send(DevAiAuthController.VERIFY_CONFIRM, "{" + fields + ",\"code\":\"123456\"}"))) {
                        assertThat(seen.status()).as(fields).isEqualTo(400);
                        assertThat(seen.body()).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");
                    }
                }
            }
            assertThat(http.mail.sentCount(EMAIL)).isZero();
        });
    }

    /** 서버가 만든 아이디는 표식이 지워지거나 만료된 뒤에도, 스위치를 꺼도 아이디 방식으로 인증되지 않는다. */
    @Test
    void aServerIssuedLoginIdIsNeverAcceptedByTheLoginIdWay() {
        withOn(http -> {
            http.request(EMAIL, http.marker(EMAIL, PASSWORD));
            assertLoginIdWayRefused(http, http.code(EMAIL));
            env.db.remove(IDENTITY, Map.of("pk", rows("SIGNUPMARKER").get(0).get("pk"), "sk", DevAiAuthFlowTest.s("SIGNUPMARKER")));
            assertLoginIdWayRefused(http, http.code(EMAIL));
        });
        with(http -> assertLoginIdWayRefused(http, "123456"));
    }

    private void assertLoginIdWayRefused(Http http, String code) throws Exception {
        String loginId = loginRow().get("pk").s().substring("LOGIN#".length());
        var before = env.db.items(IDENTITY);
        assertThat(http.timed(DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"" + loginId + "\"}"))
                .isEqualTo(http.timed(DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"nobody.dev\"}"));
        assertThat(http.timed(DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"" + loginId + "\",\"code\":\"" + code + "\"}"))
                .isEqualTo(http.timed(DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"nobody.dev\",\"code\":\"" + code + "\"}"));
        assertThat(env.db.items(IDENTITY)).containsExactlyInAnyOrderElementsOf(before);
        assertThat(status()).isEqualTo("INACTIVE");
    }

    @Test
    void anAccountWithAChosenLoginIdKeepsTheLoginIdWayOnly() {
        withOn(http -> {
            http.send(DevAiAuthController.SIGNUP,
                    "{\"loginId\":\"mina.dev\",\"email\":\"" + EMAIL + "\",\"password\":\"" + PASSWORD + "\"" + CONSENT);
            assertThat(http.request(EMAIL, DevAiSignupMarker.issue()).status()).isEqualTo(202);
            assertThat(http.mail.sentCount(EMAIL)).as("이메일만으로는 인증이 시작되지 않는다").isZero();

            assertThat(http.send(DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"mina.dev\"}").status()).isEqualTo(202);
            String code = http.code(EMAIL);
            assertThat(http.confirm(EMAIL, DevAiSignupMarker.issue(), code).status()).isEqualTo(400);
            assertThat(http.send(DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"mina.dev\",\"code\":\"" + code + "\"}").status())
                    .isEqualTo(200);
        });
    }

    @Test
    void theEmailWayIsRefusedAsBeforeWhileTheSwitchIsOff() {
        with(http -> {
            assertThat(http.send(DevAiAuthController.VERIFY_REQUEST, marked(EMAIL, DevAiSignupMarker.issue()) + "}").status()).isEqualTo(400);
            assertThat(http.send(DevAiAuthController.VERIFY_CONFIRM,
                    marked(EMAIL, DevAiSignupMarker.issue()) + ",\"code\":\"123456\"}").status()).isEqualTo(400);
        }, DevAiEmailSignupSwitchTest.LOGIN_ON);
    }

    /** 새로 읽는 두 행 중 하나라도 읽지 못하면 이메일이나 표식과 무관하게 같은 503이다. */
    @Test
    void aStoreFailureAnswersTheSameForEveryRequest() {
        withOn(http -> {
            String marker = http.marker(EMAIL, PASSWORD);
            http.request(EMAIL, marker);
            String code = http.code(EMAIL);
            for (String key : List.of("EMAIL#", "SIGNUPMARKER")) {
                unreadable = key;
                Seen down = http.request("nobody@example.com", DevAiSignupMarker.issue());
                assertThat(down.status()).isEqualTo(503);
                for (String candidate : List.of(marker, DevAiSignupMarker.issue())) {
                    assertThat(http.request(EMAIL, candidate)).as(key).isEqualTo(down);
                    assertThat(http.confirm(EMAIL, candidate, code)).as(key).isEqualTo(down);
                }
            }
            unreadable = null;
            assertThat(http.confirm(EMAIL, marker, code).status()).isEqualTo(200);
        });
    }

    // ---- 이메일 로그인 ----------------------------------------------------------------

    @Test
    void emailLoginAcceptsOnlyThePasswordOfTheVerifiedSignup() {
        withOn(http -> {
            String first = http.marker(EMAIL, "first-password");
            String second = http.marker(EMAIL, "second-password");
            http.request(EMAIL, first);
            String code = http.code(EMAIL);
            assertThat(http.confirm(EMAIL, second, code).status()).isEqualTo(400);
            assertLogin(http, EMAIL, null, "first-password", "second-password");

            assertThat(http.confirm(EMAIL, first, code).status()).isEqualTo(200);
            assertLogin(http, EMAIL, "first-password", "second-password");
        });
    }

    @Test
    void emailLoginAcceptsOnlyTheVerifiedSignupWhenTheFirstOneChoseALoginId() {
        withOn(http -> {
            http.signupWithLoginId("mina.dev", EMAIL, "first-password");
            String second = http.marker(EMAIL, "second-password");
            http.request(EMAIL, second);
            assertThat(http.mail.sentCount(EMAIL)).isZero();
            http.send(DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"mina.dev\"}");
            String code = http.code(EMAIL);
            assertThat(http.confirm(EMAIL, second, code).status()).isEqualTo(400);
            assertLogin(http, EMAIL, null, "first-password", "second-password");

            assertThat(http.send(DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"mina.dev\",\"code\":\"" + code + "\"}").status())
                    .isEqualTo(200);
            assertLogin(http, EMAIL, "first-password", "second-password");
            assertLogin(http, "mina.dev", "first-password", "second-password");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void emailLoginAcceptsOnlyTheVerifiedSignupAfterThePendingWindow(boolean firstChoseALoginId) {
        withOn(http -> {
            String first = DevAiSignupMarker.issue();
            if (firstChoseALoginId) {
                http.signupWithLoginId("mina.dev", EMAIL, "first-password");
            } else {
                first = http.marker(EMAIL, "first-password");
            }
            env.clock.now = env.clock.now.plusSeconds(86_401);
            String second = http.marker(EMAIL, "second-password");
            http.request(EMAIL, first);
            http.send(DevAiAuthController.VERIFY_REQUEST, "{\"loginId\":\"mina.dev\"}");
            assertThat(http.mail.sentCount(EMAIL)).as("앞선 가입에는 코드가 나가지 않는다").isZero();
            http.request(EMAIL, second);
            String code = http.code(EMAIL);
            assertThat(http.confirm(EMAIL, first, code).status()).isEqualTo(400);
            assertThat(http.send(DevAiAuthController.VERIFY_CONFIRM, "{\"loginId\":\"mina.dev\",\"code\":\"" + code + "\"}").status())
                    .isEqualTo(400);
            assertLogin(http, EMAIL, null, "first-password", "second-password");

            assertThat(http.confirm(EMAIL, second, code).status()).isEqualTo(200);
            assertLogin(http, EMAIL, "second-password", "first-password");
            assertLogin(http, "mina.dev", null, "first-password", "second-password");
        });
    }

    /** @param accepted 로그인되는 비밀번호. 없으면 null. 나머지는 모두 없는 이메일과 같은 응답이다 */
    private void assertLogin(Http http, String id, String accepted, String... refused) throws Exception {
        Seen unknown = http.login("nobody@example.com", PASSWORD);
        assertThat(unknown.status()).isEqualTo(401);
        for (String password : refused) {
            assertThat(http.login(id, password)).as(password).isEqualTo(unknown);
        }
        if (accepted != null) {
            assertThat(http.login(id, accepted).status()).isEqualTo(200);
        }
    }

    private String status() {
        return env.db.item(STATUS, Map.of("accountId", loginRow().get("accountId"))).get("accountStatus").s();
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    private static String marked(String email, String marker) {
        return "{\"email\":\"" + email + "\",\"signupMarker\":\"" + marker + "\"";
    }
}
