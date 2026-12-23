package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.http.DevAiGoogleSignupController;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.GoogleAccessPolicy;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Callback;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConfirmRequired;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Failed;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiGoogleLoginFlowTest.param;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Google 가입 확인(부록 O)을 실제 조립, 실제 보안 체인, 실제 어댑터로 돌린다. 저장소는 메모리이고 Google 응답만 가짜다.
 */
class DevAiGoogleSignupFlowTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String EMAIL = "person@gmail.com";
    private static final String SUB = "google-sub-0001";
    private static final String TERMS = "platform.identity.dev-ai-auth.terms=";
    private static final String AGREED = "{\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"}";
    private static final ConsentEntry CONNECT = new ConsentEntry("client-42", "uid-A", "a".repeat(64), "read write");
    private static final String[] ON = {
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED=true",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ACCESSMODE=open",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTID=google-client",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTSECRETID=secret/google",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_REDIRECTURI=https://api.example.test/callback",
            "PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=devai-identity-disconnect",
            "platform.identity.dev-ai.fe-origin=" + ORIGIN,
            "platform.identity.disconnect.enabled=true"};

    private final DevAiDisconnectDynamoFlowTest.Env env = new DevAiDisconnectDynamoFlowTest.Env();
    private int address;

    private interface Body {
        void run(App app) throws Exception;
    }

    private record App(MockMvc mvc, DevAiAuthServices services, GoogleSignupService signup, GoogleAccessPolicy access, boolean signupEnabled) {
    }

    private void with(Body body, String... extra) {
        env.runner(ON).withPropertyValues(extra).run(context -> {
            assertThat(context).hasNotFailed();
            try {
                body.run(new App(DevAiDisconnectDynamoFlowTest.mvc(context), DevMailboxes.services(context),
                        context.getBean(GoogleSignupService.class), context.getBean(GoogleAccessPolicy.class),
                        !List.of(extra).contains("platform.identity.dev-ai-auth.signup-enabled=false")));
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    // ---- 도우미 --------------------------------------------------------------------

    private Callback callback(App app, String sub, String email, ConsentEntry entry) {
        String[] nonce = new String[1];
        var service = new GoogleOidcLoginService(new DynamoOAuthStateAdapter(env.db, IDENTITY), (code, verifier, redirect) -> {
            long now = env.clock.instant().getEpochSecond();
            return new GoogleIdToken("https://accounts.google.com", sub, "google-client", "google-client", nonce[0], email, true,
                    now + 600, now, null, now);
        }, app.access(), new DynamoGoogleAccountAdapter(env.db, IDENTITY, STATUS, env.clock,
                new com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer(
                        com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider.forEmailIndex("secret/email", "k1", id -> env.emailKey)),
                0, app.signupEnabled()), app.services().session(), app.signup(), env.clock, "google-client", "https://api.example.test/callback", 10);
        var started = service.start(entry);
        nonce[0] = param(started.authorizationUrl(), "nonce");
        return service.complete("code", param(started.authorizationUrl(), "state"), null, started.bindingCookie());
    }

    private String pending(App app, boolean newAccount, ConsentEntry entry) {
        ConfirmRequired confirm = (ConfirmRequired) callback(app, SUB, EMAIL, entry);
        assertThat(confirm.newAccount()).isEqualTo(newAccount);
        assertThat(confirm.toString()).doesNotContain(confirm.pendingCookie());
        return confirm.pendingCookie();
    }

    private MockHttpServletResponse send(App app, MockHttpServletRequestBuilder request, String cookie, String origin, String json) throws Exception {
        // 요청마다 다른 주소를 쓴다. 요청 제한은 여기서 시험하는 대상이 아니다.
        String from = "203.0.113." + (++address % 250 + 1);
        request.with(r -> {
            r.setRemoteAddr(from);
            return r;
        });
        if (cookie != null) {
            request.cookie(new Cookie(DevAiGoogleSignupController.COOKIE, cookie));
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        if (json != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        var response = app.mvc().perform(request).andReturn().getResponse();
        if (response.getStatus() != 404) {
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
        }
        return response;
    }

    private MockHttpServletResponse confirm(App app, String cookie, String json) throws Exception {
        return send(app, post(DevAiGoogleSignupController.CONFIRM), cookie, ORIGIN, json);
    }

    private MockHttpServletResponse view(App app, String cookie) throws Exception {
        return send(app, get(DevAiGoogleSignupController.VIEW), cookie, ORIGIN, null);
    }

    private MockHttpServletResponse disconnectAccess(App app, String cookie) throws Exception {
        return send(app, post(DevAiGoogleSignupController.DISCONNECT_ACCESS), cookie, ORIGIN, "{}");
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus() + " " + response.getContentAsString()).isEqualTo(status + " {\"error\":\"" + code + "\"}");
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    private UUID account(String sub) {
        var row = env.db.item(IDENTITY, Map.of("pk", s("EXT#google#" + sub), "sk", s("OWNER")));
        return row == null ? null : UUID.fromString(row.get("accountId").s());
    }

    private List<Map<String, AttributeValue>> rows(String pkPrefix, String skPrefix) {
        return env.db.items(IDENTITY).stream()
                .filter(i -> i.get("pk").s().startsWith(pkPrefix) && i.get("sk").s().startsWith(skPrefix)).toList();
    }

    private List<Map<String, AttributeValue>> consents() {
        return rows("ACCT#", "CONSENT_TERMS#");
    }

    private long audits(String action) {
        return rows("ACCT#", "AUDIT#").stream().filter(i -> i.get("action").s().equals(action)).count();
    }

    private void assertNoAccount() {
        assertThat(env.db.itemCount(STATUS)).isZero();
        assertThat(rows("ACCT#", "")).isEmpty();
        assertThat(rows("EMAIL#", "")).isEmpty();
        assertThat(rows("EXT#", "")).isEmpty();
    }

    private UUID signedUp(App app) throws Exception {
        assertThat(confirm(app, pending(app, true, null), AGREED).getStatus()).isEqualTo(200);
        return account(SUB);
    }

    private void status(UUID account, String attribute, AttributeValue value) {
        env.db.setAttribute(STATUS, Map.of("accountId", s(account.toString())), attribute, value);
    }

    private void dropConsents(UUID account) {
        env.db.remove(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#1.0")));
    }

    // ---- 신규 가입 -------------------------------------------------------------------

    @Test
    void theCallbackAloneCreatesNothingAndTheConfirmationCreatesEverythingAtOnce() {
        with(app -> {
            String cookie = pending(app, true, null);
            assertNoAccount();

            var seen = view(app, cookie);
            assertThat(seen.getStatus()).isEqualTo(200);
            assertThat(seen.getContentAsString()).contains("\"kind\":\"signup\"", "\"maskedEmail\":\"p***@gmail.com\"",
                    "\"termsVersion\":\"1.0\"", "\"ageRequired\":true", "\"expiresIn\":600").doesNotContain(EMAIL, SUB);

            var response = confirm(app, cookie, AGREED);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).contains("accessToken", "\"tokenType\":\"Bearer\"", "expiresAt")
                    .doesNotContain("entry", EMAIL, SUB);
            assertThat(response.getHeaders("Set-Cookie")).hasSize(2)
                    .anySatisfy(c -> assertThat(c).startsWith("__Secure-devai_refresh="))
                    .anySatisfy(c -> assertThat(c).startsWith(DevAiGoogleSignupController.COOKIE + "=;").contains("Max-Age=0"));

            UUID account = account(SUB);
            assertThat(consents()).singleElement().satisfies(row -> {
                assertThat(row.get("pk").s()).isEqualTo("ACCT#" + account);
                assertThat(row.get("sk").s()).isEqualTo("CONSENT_TERMS#1.0");
                assertThat(row.get("channel").s()).isEqualTo("google");
                assertThat(row).containsKeys("agreedAt", "ageConfirmedAt", "privacyNoticeVersion");
            });
            assertThat(audits("DEV_AI_GOOGLE_SIGNUP")).isEqualTo(1);
            assertThat(audits("DEV_AI_GOOGLE_LOGIN")).isEqualTo(1);
            assertThat(rows("LOGIN#", "")).isEmpty();
            assertThat(rows("ACCT#", "CRED#")).isEmpty();
            assertThat(rows("GSIGNUP#", "")).singleElement()
                    .satisfies(row -> assertThat(row).containsKey("consumedAt").doesNotContainKeys("sub", "email"));
            assertThat(env.db.allStringValues()).as("쿠키 원문은 저장하지 않는다").noneMatch(v -> v.contains(cookie));

            assertError(confirm(app, cookie, AGREED), 410, "SIGNUP_EXPIRED");
            assertThat(callback(app, SUB, EMAIL, null)).as("동의를 다시 묻지 않는다").isInstanceOf(Succeeded.class);
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
        });
    }

    @Test
    void missingConfirmationsMalformedBodiesAndOtherVersionsKeepThePending() {
        with(app -> {
            String cookie = pending(app, true, null);
            Map<String, List<String>> refused = Map.of(
                    "400 SIGNUP_CONSENT_REQUIRED", List.of("{}", AGREED.replace("\"ageConfirmed\":true", "\"ageConfirmed\":false"),
                            AGREED.replace("\"termsAgreed\":true", "\"termsAgreed\":false"), "{\"termsAgreed\":true,\"termsVersion\":\"1.0\"}"),
                    "400 INVALID_REQUEST", List.of(AGREED.replace("\"ageConfirmed\":true", "\"ageConfirmed\":\"true\""),
                            AGREED.replace("\"termsAgreed\":true", "\"termsAgreed\":1"), AGREED.replace("}", ",\"email\":\"x\"}"),
                            AGREED.replace("\"1.0\"", "1.0"), "[]", "null", "not-json"),
                    "409 TERMS_CHANGED", List.of(AGREED.replace("1.0", "0.9")));
            for (var expected : refused.entrySet()) {
                for (String json : expected.getValue()) {
                    var response = confirm(app, cookie, json);
                    assertError(response, Integer.parseInt(expected.getKey().substring(0, 3)), expected.getKey().substring(4));
                }
            }
            assertNoAccount();
            assertThat(confirm(app, cookie, AGREED).getStatus()).isEqualTo(200);
        });
    }

    @Test
    void theCookieAndTheExactOriginAreBothRequired() {
        with(app -> {
            String cookie = pending(app, true, null);
            for (String origin : new String[] {null, "https://evil.example.test", "null"}) {
                for (var request : List.of(post(DevAiGoogleSignupController.CONFIRM), post(DevAiGoogleSignupController.DISCONNECT_ACCESS),
                        get(DevAiGoogleSignupController.VIEW))) {
                    assertThat(send(app, request, cookie, origin, AGREED).getStatus()).isEqualTo(403);
                }
            }
            for (String other : new String[] {null, SecureTokenGenerator.urlToken()}) {
                assertError(confirm(app, other, AGREED), 410, "SIGNUP_EXPIRED");
                assertError(view(app, other), 410, "SIGNUP_EXPIRED");
                assertError(disconnectAccess(app, other), 410, "SIGNUP_EXPIRED");
            }
            assertNoAccount();
        });
    }

    @Test
    void aPendingLivesSixHundredSecondsAndLookingAtItChangesNothing() {
        with(app -> {
            String cookie = pending(app, true, null);
            var before = rows("GSIGNUP#", "");
            env.clock.now = env.clock.now.plusSeconds(599);
            for (int i = 0; i < 3; i++) {
                assertThat(view(app, cookie).getContentAsString()).contains("\"expiresIn\":1");
            }
            assertThat(rows("GSIGNUP#", "")).isEqualTo(before);
            env.clock.now = env.clock.now.plusSeconds(1);
            assertError(view(app, cookie), 410, "SIGNUP_EXPIRED");
            assertError(confirm(app, cookie, AGREED), 410, "SIGNUP_EXPIRED");
            assertNoAccount();

            String second = pending(app, true, null);
            env.clock.now = env.clock.now.plusSeconds(599);
            assertThat(confirm(app, second, AGREED).getStatus()).isEqualTo(200);
        });
    }

    /** 같은 대기의 동시 확인도, 같은 Google 계정의 두 탭도 계정은 하나다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentConfirmationsCreateOneAccount(boolean samePending) {
        with(app -> {
            String first = pending(app, true, null);
            String second = samePending ? first : pending(app, true, null);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<GoogleSignupService.Result>> results = new ArrayList<>();
            try (var pool = Executors.newFixedThreadPool(4)) {
                for (String cookie : List.of(first, second, first, second)) {
                    results.add(pool.submit(() -> {
                        start.await();
                        return app.signup().confirm(cookie, true, true, "1.0");
                    }));
                }
                start.countDown();
                int confirmed = 0;
                for (var result : results) {
                    if (result.get() instanceof GoogleSignupService.Confirmed) {
                        confirmed++;
                    } else {
                        assertThat(result.get()).isInstanceOf(GoogleSignupService.Expired.class);
                    }
                }
                assertThat(confirmed).isEqualTo(1);
            }
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
            assertThat(consents()).hasSize(1);
        });
    }

    @Test
    void anEmailVerifiedWhileTheScreenWasOpenIsNotLinked() {
        with(app -> {
            String cookie = pending(app, true, CONNECT);
            app.services().signup().signup("person.dev", EMAIL, "correct-horse", DevMailboxes.AGREED);
            app.services().verification().request("person.dev");
            app.services().verification().confirm("person.dev", DevMailboxes.of(app.services()).peek(EMAIL).orElseThrow());

            var response = confirm(app, cookie, AGREED);
            assertThat(response.getStatus()).isEqualTo(409);
            assertThat(response.getContentAsString()).contains("\"error\":\"email_in_use\"", "\"clientId\":\"client-42\"",
                    "\"interactionUid\":\"uid-A\"", "\"bindingHash\":\"" + "a".repeat(64) + "\"", "\"scope\":\"read write\"");
            assertThat(account(SUB)).isNull();
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
            assertThat(audits("DEV_AI_GOOGLE_EMAIL_IN_USE")).isEqualTo(1);
            assertThat(((Failed) callback(app, SUB, EMAIL, null)).errorCode()).isEqualTo("email_in_use");
        });
    }

    /** 인수 조건은 확인하는 시점의 값으로 판정한다. */
    @Test
    void aPendingEmailSignupSuspendedWhileTheScreenWasOpenIsNotTakenOver() {
        with(app -> {
            app.services().signup().signup("person.dev", EMAIL, "correct-horse", DevMailboxes.AGREED);
            String cookie = pending(app, true, null);
            UUID earlier = UUID.fromString(rows("LOGIN#", "OWNER").get(0).get("accountId").s());
            status(earlier, "accountStatus", s("SUSPENDED"));
            assertError(confirm(app, cookie, AGREED), 409, "general_error");
            assertThat(account(SUB)).isNull();

            status(earlier, "accountStatus", s("INACTIVE"));
            assertThat(confirm(app, cookie, AGREED).getStatus()).isEqualTo(200);
            assertThat(rows("EMAIL#", "OWNER")).singleElement()
                    .satisfies(row -> assertThat(row.get("accountId").s()).isEqualTo(account(SUB).toString()));
        });
    }

    @Test
    void whenSignupIsClosedNeitherANewPendingNorAnOpenOneCreatesAnAccount() {
        String[] cookie = new String[1];
        with(app -> cookie[0] = pending(app, true, null));
        with(app -> {
            assertError(confirm(app, cookie[0], AGREED), 503, "temporarily_unavailable");
            int before = rows("GSIGNUP#", "").size();
            assertThat(((Failed) callback(app, SUB, EMAIL, null)).errorCode()).isEqualTo("general_error");
            assertThat(callback(app, "other-sub", "user@company.example", null)).as("권위 없는 이메일").isInstanceOf(Failed.class);
            assertThat(rows("GSIGNUP#", "")).hasSize(before);
            assertNoAccount();
        }, "platform.identity.dev-ai-auth.signup-enabled=false");
        with(this::signedUp);
        with(app -> assertThat(callback(app, SUB, EMAIL, null)).as("기존 이용자는 그대로 로그인한다").isInstanceOf(Succeeded.class),
                "platform.identity.dev-ai-auth.signup-enabled=false");
    }

    @Test
    void aFailedWriteCreatesNothingAndAnUnknownResultIsReadAgain() {
        with(app -> {
            String cookie = pending(app, true, null);
            env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT, InMemoryDynamoDb.sdkFailure("down"), null));
            assertError(confirm(app, cookie, AGREED), 503, "temporarily_unavailable");
            assertNoAccount();
            env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.COMMIT_THEN_THROW, InMemoryDynamoDb.sdkFailure("lost"), null));
            assertThat(confirm(app, cookie, AGREED).getStatus()).isEqualTo(200);
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
        });
    }

    @Test
    void connectingReturnsTheFourEntryValuesOnSuccess() {
        with(app -> {
            var response = confirm(app, pending(app, true, CONNECT), AGREED);
            assertThat(response.getContentAsString()).contains("\"entry\":{", "\"clientId\":\"client-42\"", "\"interactionUid\":\"uid-A\"",
                    "\"scope\":\"read write\"");
        });
    }

    // ---- 재동의 ---------------------------------------------------------------------

    @Test
    void onlyAChangeThatNeedsReagreementAsksAnExistingUserAgain() {
        with(this::signedUp);
        UUID account = account(SUB);
        with(app -> assertThat(callback(app, SUB, EMAIL, null)).isInstanceOf(Succeeded.class),
                TERMS + "1.0|2020-01-01|reagree;1.1|2020-02-01|notice");
        with(app -> {
            long families = rows("ACCT#", "RFAM#").size() + rows("RFAM#", "").size();
            String cookie = pending(app, false, CONNECT);
            assertThat(rows("ACCT#", "RFAM#").size() + rows("RFAM#", "").size()).as("그만두면 새 세션이 없다").isEqualTo(families);
            assertThat(view(app, cookie).getContentAsString()).contains("\"kind\":\"terms\"", "\"ageRequired\":false", "\"termsVersion\":\"2.0\"",
                    "\"maskedEmail\":\"p***@gmail.com\"");
            assertError(confirm(app, cookie, AGREED), 409, "TERMS_CHANGED");
            String other = pending(app, false, null);
            // 연령 확인 기록이 있으므로 약관만 다시 받는다.
            for (String tab : List.of(cookie, other)) {
                assertThat(confirm(app, tab, "{\"termsAgreed\":true,\"termsVersion\":\"2.0\"}").getStatus()).isEqualTo(200);
            }
            assertThat(consents()).extracting(i -> i.get("sk").s()).containsExactlyInAnyOrder("CONSENT_TERMS#1.0", "CONSENT_TERMS#2.0");
            assertThat(consents()).filteredOn(i -> i.get("sk").s().endsWith("2.0")).allSatisfy(i -> assertThat(i).doesNotContainKey("ageConfirmedAt"));
            assertThat(rows("ACCT#", "AUDIT#")).filteredOn(i -> i.get("action").s().equals("DEV_AI_TERMS_REAGREED")).singleElement()
                    .satisfies(i -> assertThat(i.get("entry").s()).as("연결 중에 한 재동의").isEqualTo("connect"));
            assertThat(account(SUB)).isEqualTo(account);
            assertThat(callback(app, SUB, EMAIL, null)).isInstanceOf(Succeeded.class);
        }, TERMS + "1.0|2020-01-01|reagree;2.0|2020-03-01|reagree");
    }

    @Test
    void anExistingAccountWithoutARecordConfirmsAgeAndTerms() {
        with(app -> {
            UUID account = signedUp(app);
            dropConsents(account);
            env.clock.now = env.clock.now.plusSeconds(100);
            String cookie = pending(app, false, null);
            assertThat(consents()).isEmpty();
            assertThat(view(app, cookie).getContentAsString()).contains("\"kind\":\"terms\"", "\"ageRequired\":true");
            assertError(confirm(app, cookie, "{\"termsAgreed\":true,\"termsVersion\":\"1.0\"}"), 400, "SIGNUP_CONSENT_REQUIRED");
            assertThat(confirm(app, cookie, AGREED).getStatus()).isEqualTo(200);
            assertThat(consents()).singleElement().satisfies(row ->
                    assertThat(row.get("ageConfirmedAt").n()).isEqualTo(Long.toString(env.clock.instant().getEpochSecond())));
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
            assertThat(rows("ACCT#", "AUDIT#")).filteredOn(i -> i.get("action").s().equals("DEV_AI_TERMS_REAGREED")).singleElement()
                    .satisfies(i -> assertThat(i.get("entry").s()).as("연결 없이 한 재동의").isEqualTo("web"));
        });
    }

    /** 같은 대기는 한 번만 확인되고, 두 탭의 대기는 각각 끝난다. 어느 쪽이든 동의 기록과 감사는 하나다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentReagreementsLeaveOneRecordAndOneAudit(boolean samePending) {
        with(app -> {
            dropConsents(signedUp(app));
            for (int round = 0; round < 10; round++) {
                String first = pending(app, false, null);
                String second = samePending ? first : pending(app, false, null);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<GoogleSignupService.Result>> results = new ArrayList<>();
                try (var pool = Executors.newFixedThreadPool(2)) {
                    for (String cookie : List.of(first, second)) {
                        results.add(pool.submit(() -> {
                            start.await();
                            return app.signup().confirm(cookie, true, true, "1.0");
                        }));
                    }
                    start.countDown();
                    int confirmed = 0;
                    for (var result : results) {
                        confirmed += result.get() instanceof GoogleSignupService.Confirmed ? 1 : 0;
                    }
                    assertThat(confirmed).isEqualTo(samePending ? 1 : 2);
                }
                assertThat(consents()).hasSize(1);
                assertThat(audits("DEV_AI_TERMS_REAGREED")).isEqualTo(round + 1);
                dropConsents(account(SUB));
            }
        });
    }

    /** 저장됐는지 알 수 없으면 성공으로 답하지 않는다. 저장된 동의는 남아 있어 다시 로그인하면 이어진다. */
    @Test
    void aReagreementStoredWithoutAnAnswerIsUnavailableAndTheNextLoginSucceeds() {
        with(app -> {
            dropConsents(signedUp(app));
            String cookie = pending(app, false, null);
            env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.COMMIT_THEN_THROW, InMemoryDynamoDb.sdkFailure("lost"), null));
            assertError(confirm(app, cookie, AGREED), 503, "temporarily_unavailable");
            assertThat(consents()).hasSize(1);
            assertError(confirm(app, cookie, AGREED), 410, "SIGNUP_EXPIRED");
            assertThat(callback(app, SUB, EMAIL, null)).isInstanceOf(Succeeded.class);
            assertThat(consents()).hasSize(1);
            assertThat(audits("DEV_AI_TERMS_REAGREED")).isEqualTo(1);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "ACCESS_REVOKED", "REVOKE_PENDING", "REVOKED_AND_RESTORED", "MCP_REVOKED"})
    void aBlockedAccountCannotReagreeOrGetDisconnectAccess(String condition) {
        with(app -> {
            UUID account = signedUp(app);
            dropConsents(account);
            String cookie = pending(app, false, null);
            String later = Long.toString(env.clock.instant().getEpochSecond());
            switch (condition) {
                case "SUSPENDED" -> status(account, "accountStatus", s("SUSPENDED"));
                case "ACCESS_REVOKED" -> status(account, "devAiAccess", s("REVOKED"));
                case "REVOKE_PENDING" -> env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"), "createdAt", n(1)));
                case "MCP_REVOKED" -> status(account, "mcpRevokedAfter", n(Long.parseLong(later)));
                default -> status(account, "revokedAfter", n(Long.parseLong(later)));
            }
            assertError(confirm(app, cookie, AGREED), 403, "not_granted");
            assertError(disconnectAccess(app, cookie), 403, "not_granted");
            assertThat(consents()).isEmpty();
            assertThat(audits("DEV_AI_DISCONNECT_ACCESS_ISSUED")).isZero();
            assertThat(((Failed) callback(app, SUB, EMAIL, null)).errorCode()).as("재동의 화면으로 가지 않는다").isEqualTo("not_granted");
        });
    }

    @Test
    void whenConsentRecordsCannotBeReadNobodyIsTreatedAsAgreed() {
        with(app -> {
            UUID account = signedUp(app);
            dropConsents(account);
            String cookie = pending(app, false, null);
            env.failReads.set(true);
            assertError(confirm(app, cookie, AGREED), 503, "temporarily_unavailable");
            env.failReads.set(false);
            assertThat(consents()).isEmpty();
        });
    }

    // ---- 해제 전용 권한 ----------------------------------------------------------------

    @Test
    void declinedTermsStillAllowDisconnectingButNothingElse() {
        with(app -> {
            UUID account = signedUp(app);
            dropConsents(account);
            String cookie = pending(app, false, null);
            long callbackAt = env.clock.instant().getEpochSecond();
            env.clock.now = env.clock.now.plusSeconds(200);

            var response = disconnectAccess(app, cookie);
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getHeaders("Set-Cookie")).as("refresh를 만들지 않고 대기도 유지한다").isEmpty();
            String token = response.getContentAsString().replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
            Claims claims = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(env.signingKey)).build().parseSignedClaims(token).getPayload();
            assertThat(claims.getAudience()).containsExactly("devai-identity-disconnect");
            assertThat(claims.getSubject()).isEqualTo(account.toString());
            assertThat(claims.getExpiration().toInstant().getEpochSecond()).as("대기의 만료를 넘지 않는다").isEqualTo(callbackAt + 600);
            assertThat(claims.get("login_completed_at", Long.class)).isEqualTo(callbackAt);
            assertThat(claims.get("login_method", String.class)).isEqualTo("google");
            assertThat(audits("DEV_AI_DISCONNECT_ACCESS_ISSUED")).isEqualTo(1);

            var handoff = DevAiDisconnectDynamoFlowTest.start(app.mvc(), token, DevAiDisconnectDynamoFlowTest.BODY).getResponse();
            assertThat(handoff.getStatus()).isEqualTo(200);
            // 다른 모든 경로가 쓰는 검증기는 일반 aud만 받는다.
            assertThat(new DevAiAccessTokenVerifier(app.services().signingKeys(), "urn:test:issuer", "test-audience", env.clock).verify(token)).isEmpty();
            assertThat(app.services().session().refresh(token)).isNotInstanceOf(DevAiSessionService.RefreshSuccess.class);

            // 해제한 뒤에도 같은 대기로 동의를 이어 갈 수 있다.
            assertThat(disconnectAccess(app, cookie).getStatus()).isEqualTo(200);
            assertThat(confirm(app, cookie, AGREED).getStatus()).isEqualTo(200);
            assertError(disconnectAccess(app, cookie), 410, "SIGNUP_EXPIRED");
        });
    }

    /** 부록 P.6: 이미 발급한 해제 전용 Access도 그 뒤에 올라간 폐기 시각을 따른다. */
    @Test
    void aRevocationAfterIssuanceClosesTheDisconnectOnlyAccess() {
        with(app -> {
            UUID account = signedUp(app);
            dropConsents(account);
            String token = accessOf(disconnectAccess(app, pending(app, false, null)).getContentAsString());
            long issuedAt = env.clock.instant().getEpochSecond();
            env.clock.now = env.clock.now.plusSeconds(30);
            status(account, "revokedAfter", n(issuedAt - 1));
            assertThat(DevAiDisconnectDynamoFlowTest.start(app.mvc(), token, DevAiDisconnectDynamoFlowTest.BODY).getResponse().getStatus())
                    .as("발급보다 이른 폐기").isEqualTo(200);
            status(account, "revokedAfter", n(issuedAt + 30));
            var refused = DevAiDisconnectDynamoFlowTest.start(app.mvc(), token, DevAiDisconnectDynamoFlowTest.BODY).getResponse();
            assertThat(refused.getStatus() + " " + refused.getContentAsString()).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
        });
    }

    /** O-T28: 해제 전용 Access를 실제 동의 경로 두 곳에 보낸다. */
    @Test
    void theDisconnectOnlyAccessIsRefusedByBothConsentRoutes() {
        env.runner(ON).withPropertyValues("platform.identity.dev-ai.consent-confirm.enabled=true",
                "platform.identity.dev-ai.consent-clients[0].client-id=client-42", "platform.identity.dev-ai.consent-clients[0].name=Test App",
                "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write")
                .withUserConfiguration(com.ranikunlabs.platform.identity.adapter.http.DevAiConsentHttpConfiguration.class).run(context -> {
                    assertThat(context).hasNotFailed();
                    var app = new App(DevAiDisconnectDynamoFlowTest.mvc(context), DevMailboxes.services(context),
                            context.getBean(GoogleSignupService.class), context.getBean(GoogleAccessPolicy.class), true);
                    var signedUp = confirm(app, pending(app, true, CONNECT), AGREED);
                    dropConsents(account(SUB));
                    String narrow = disconnectAccess(app, pending(app, false, CONNECT)).getContentAsString();
                    String base = "/api/v1/auth/dev-ai/consent/";
                    String values = "{\"clientId\":\"client-42\",\"interactionUid\":\"uid-A\",\"scope\":\"read write\"";
                    for (var request : Map.of(base + "token", values + "}", base + "confirm",
                            values + ",\"bindingHash\":\"" + "a".repeat(64) + "\",\"consentToken\":\"" + "x".repeat(43) + "\"}").entrySet()) {
                        assertError(send(app, post(request.getKey()).header("Authorization", "Bearer " + accessOf(narrow)), null, ORIGIN,
                                request.getValue()), 401, "UNAUTHENTICATED");
                        assertThat(send(app, post(request.getKey()).header("Authorization", "Bearer " + accessOf(signedUp.getContentAsString())),
                                null, ORIGIN, request.getValue()).getStatus()).as("일반 Access는 인증을 통과한다").isNotEqualTo(401);
                    }
                });
    }

    private static String accessOf(String body) {
        return body.replaceAll(".*\"accessToken\":\"([^\"]+)\".*", "$1");
    }

    @Test
    void aSignupPendingGetsNoDisconnectAccessAndTheKindsNeverMix() {
        with(app -> {
            String cookie = pending(app, true, null);
            assertError(disconnectAccess(app, cookie), 410, "SIGNUP_EXPIRED");
            var pendings = new DynamoGoogleSignupPendingAdapter(env.db, IDENTITY, STATUS, 0);
            long now = env.clock.instant().getEpochSecond();
            String signupHash = rows("GSIGNUP#", "").get(0).get("pk").s().substring("GSIGNUP#".length());
            var consent = new com.ranikunlabs.platform.identity.application.port.devai.TermsConsent("1.0", "1.0", "google", true, now);
            assertThat(pendings.confirmReagreement(signupHash, UUID.randomUUID(), now, consent, "web", now))
                    .isEqualTo(com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Reagreement.EXPIRED);
            assertNoAccount();
        });
    }

    // ---- 설정·경로 --------------------------------------------------------------------

    @Test
    void withTheGoogleFlagOffAllThreePathsAreGoneEvenForAnOpenPending() {
        String[] cookie = new String[1];
        with(app -> cookie[0] = pending(app, true, null));
        with(app -> { }, "platform.identity.dev-ai-auth.max-attempts=3");
        env.runner("platform.identity.dev-ai.fe-origin=" + ORIGIN).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(GoogleSignupService.class);
            var app = new App(DevAiDisconnectDynamoFlowTest.mvc(context), null, null, null, true);
            assertThat(confirm(app, cookie[0], AGREED).getStatus()).isEqualTo(404);
            assertThat(view(app, cookie[0]).getStatus()).isEqualTo(404);
            assertThat(disconnectAccess(app, cookie[0]).getStatus()).isEqualTo(404);
        });
        assertNoAccount();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=", "PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=test-audience",
            "PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=another-value", "platform.identity.dev-ai-auth.audience=devai-identity-disconnect"})
    void googleStartsOnlyWithTheContractDisconnectAudience(String setting) {
        env.runner(ON).withPropertyValues(setting).run(context -> assertThat(context).hasFailed());
    }

    /** Google이 꺼져 있어도 해제 경로가 켜져 있으면 aud를 확인한다. 비어 있으면 해제 전용 Access를 받지 않을 뿐이다. */
    @Test
    void theDisconnectRouteAloneAlsoRequiresTheContractAudience() {
        String name = "PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=";
        String on = "platform.identity.disconnect.enabled=true";
        env.runner(on, name + "another-value").run(context -> assertThat(context).hasFailed().getFailure()
                .rootCause().hasMessageContaining("disconnect-only audience"));
        for (String allowed : new String[] {"", "devai-identity-disconnect"}) {
            env.runner(on, name + allowed).run(context -> assertThat(context).hasNotFailed());
        }
    }

    @Test
    void googleDoesNotStartWithoutTerms() {
        env.runner(ON).withPropertyValues(TERMS, "platform.identity.dev-ai-auth.privacy-notice-version=")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void preflightAllowsCredentialsOnlyForTheExactFrontendOriginAndMethod() {
        with(app -> {
            for (var path : Map.of(DevAiGoogleSignupController.VIEW, "GET", DevAiGoogleSignupController.CONFIRM, "POST",
                    DevAiGoogleSignupController.DISCONNECT_ACCESS, "POST").entrySet()) {
                var ok = app.mvc().perform(options(path.getKey()).header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", path.getValue()).header("Access-Control-Request-Headers", "content-type"))
                        .andReturn().getResponse();
                assertThat(ok.getStatus()).isEqualTo(200);
                assertThat(ok.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
                assertThat(ok.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
                assertThat(ok.getHeader("Access-Control-Allow-Methods")).isEqualTo(path.getValue() + ",OPTIONS");
                var other = app.mvc().perform(options(path.getKey()).header("Origin", "https://evil.example.test")
                        .header("Access-Control-Request-Method", path.getValue())).andReturn().getResponse();
                assertThat(other.getHeader("Access-Control-Allow-Origin")).isNull();
            }
        });
    }

    // ---- 이용 범위 -------------------------------------------------------------------

    private static final String MODE = "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ACCESSMODE=";
    private static final String LIST = "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ALLOWEDEMAILHASHES=";

    private String hash(String email) {
        return new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex("secret/email", "k1", id -> env.emailKey)).indexKey(email);
    }

    /** 소비한 state 행을 뺀 모든 행. */
    private List<Map<String, AttributeValue>> everythingButStates() {
        List<Map<String, AttributeValue>> all = new ArrayList<>(env.db.items(STATUS));
        env.db.items(IDENTITY).stream().filter(i -> !i.get("pk").s().startsWith("OAUTHSTATE#")).forEach(all::add);
        return all;
    }

    private void assertRefusedWithoutATrace(App app, String email) {
        for (ConsentEntry entry : new ConsentEntry[] {null, CONNECT}) {
            var before = everythingButStates();
            assertThat(callback(app, SUB, email, entry)).isEqualTo(new Failed("general_error", entry));
            assertThat(everythingButStates()).containsExactlyInAnyOrderElementsOf(before);
        }
    }

    @Test
    void aListedEmailSignsUpLogsInConnectsAndReagreesInRestrictedMode() {
        with(app -> {
            assertThat(confirm(app, pending(app, true, CONNECT), AGREED).getStatus()).isEqualTo(200);
            assertThat(callback(app, SUB, " Person@GMAIL.com", null)).isInstanceOf(Succeeded.class);
            assertThat(callback(app, SUB, EMAIL, CONNECT)).isInstanceOf(Succeeded.class);
            dropConsents(account(SUB));
            assertThat(disconnectAccess(app, pending(app, false, null)).getStatus()).isEqualTo(200);
            assertThat(confirm(app, pending(app, false, null), AGREED).getStatus()).isEqualTo(200);
        }, MODE + "restricted", LIST + hash("other@gmail.com") + "," + hash(EMAIL));
    }

    @Test
    void anUnlistedEmailIsRefusedTheSameWayForEveryPurposeAndLeavesNoRow() {
        String[] restricted = {MODE + "restricted", LIST + hash("other@gmail.com")};
        with(app -> {
            assertRefusedWithoutATrace(app, EMAIL);
            assertNoAccount();
        }, restricted);
        with(this::signedUp);
        with(app -> assertRefusedWithoutATrace(app, EMAIL), restricted);
        dropConsents(account(SUB));
        with(app -> assertRefusedWithoutATrace(app, EMAIL), restricted);
        // 이용이 끝난 계정도 상태를 드러내는 다른 코드가 아니라 같은 응답을 받는다.
        status(account(SUB), "accountStatus", s("SUSPENDED"));
        with(app -> assertRefusedWithoutATrace(app, EMAIL), restricted);
    }

    @Test
    void emailSignupAndLoginDoNotDependOnTheGoogleAccessModeAndAListedEmailIsNotLinked() {
        with(app -> {
            app.services().signup().signup("person.dev", EMAIL, "correct-horse", DevMailboxes.AGREED);
            app.services().verification().request("person.dev");
            app.services().verification().confirm("person.dev", DevMailboxes.of(app.services()).peek(EMAIL).orElseThrow());
            assertThat(app.services().session().login("person.dev", "correct-horse")).isInstanceOf(DevAiSessionService.LoginSuccess.class);
            assertRefusedWithoutATrace(app, EMAIL);
        }, MODE + "restricted", LIST + hash("other@gmail.com"));
        with(app -> {
            assertThat(callback(app, SUB, EMAIL, null)).isEqualTo(new Failed("email_in_use", null));
            assertThat(account(SUB)).isNull();
        }, MODE + "restricted", LIST + hash(EMAIL));
    }

    @Test
    void googleLoginDoesNotStartWithoutAnExplicitAndCompleteAccessSetting() {
        for (String[] settings : List.of(new String[] {MODE}, new String[] {MODE + "restricted"},
                new String[] {MODE + "restricted", LIST + EMAIL}, new String[] {MODE + "open", LIST + hash(EMAIL)})) {
            env.runner(ON).withPropertyValues(settings).run(context -> assertThat(context).hasFailed());
        }
        env.runner().run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(GoogleAccessPolicy.class));
    }
}
