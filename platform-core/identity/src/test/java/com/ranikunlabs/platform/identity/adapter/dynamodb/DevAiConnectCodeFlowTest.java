package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiPasswordResetConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.DevConnectCodeMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.DevPasswordResetMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.HmacConnectCodeHasher;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.http.DevAiConsentHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiGoogleSignupController;
import com.ranikunlabs.platform.identity.adapter.http.DevAiPasswordResetHttpConfiguration;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService.Refused;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess;
import com.ranikunlabs.platform.identity.application.devai.GoogleAccessPolicy;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConfirmRequired;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeMailer;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiGoogleLoginFlowTest.param;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Google 로그인 이용자의 연결 확인(부록 M.7)을 실제 조립, 보안 체인, 어댑터로 돌린다. 저장소는 메모리이고 Google 응답만 가짜다. */
@ExtendWith(OutputCaptureExtension.class)
class DevAiConnectCodeFlowTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String EMAIL = "person@gmail.com";
    private static final String BASE = "/api/v1/auth/dev-ai/";
    private static final String REQUEST = BASE + "consent/email-code/request";
    private static final String CONFIRM = BASE + "consent/email-code/confirm";
    private static final String HANDOFF = "handoff";
    private static final String BINDING = "a".repeat(64);
    private static final String NEEDS_CONFIRMATION = "403 {\"error\":\"RECENT_LOGIN_REQUIRED\",\"reason\":\"connect_confirmation_required\"}";
    private static final String NEEDS_LOGIN = "403 {\"error\":\"RECENT_LOGIN_REQUIRED\"}";
    private static final String INVALID = "403 {\"error\":\"CODE_INVALID\"}";
    private static final String LIMITED = "429 {\"error\":\"CODE_LIMITED\"}";
    private static final String RESTART = "409 {\"error\":\"CONNECT_RESTART_REQUIRED\"}";
    private static final String VERIFIED = "200 {\"verified\":true}";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String[] ON = {
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED=true",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ACCESSMODE=open",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTID=google-client",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTSECRETID=secret/google",
            "PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_REDIRECTURI=https://api.example.test/callback",
            "PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE=devai-identity-disconnect",
            "platform.identity.dev-ai.fe-origin=" + ORIGIN,
            "platform.identity.disconnect.enabled=true",
            "platform.identity.dev-ai.consent-confirm.enabled=true",
            "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
            "platform.identity.dev-ai.consent-clients[0].name=Test App",
            "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write",
            "platform.identity.dev-ai.consent-clients[1].client-id=client-43",
            "platform.identity.dev-ai.consent-clients[1].name=Other App",
            "platform.identity.dev-ai.consent-clients[1].scopes-cap=read write"};

    private final DevAiDisconnectDynamoFlowTest.Env env = new DevAiDisconnectDynamoFlowTest.Env();
    private final AtomicInteger address = new AtomicInteger();
    private MockMvc mvc;
    private DevAiAuthServices services;
    private GoogleSignupService signup;
    private DevConnectCodeMailbox mailbox;

    private interface Body {
        void run() throws Exception;
    }

    private void with(Body body, String... extra) {
        env.runner(ON).withPropertyValues(extra).withUserConfiguration(DevAiConsentHttpConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            mvc = DevAiDisconnectDynamoFlowTest.mvc(context);
            services = DevMailboxes.services(context);
            signup = context.getBean(GoogleSignupService.class);
            mailbox = context.getBean(DevConnectCodeMailbox.class);
            try {
                body.run();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        });
    }

    // ---- 도우미 --------------------------------------------------------------------

    private HmacEmailIndexKeyer keyer() {
        return new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex("secret/email", "k1", id -> env.emailKey));
    }

    private long now() {
        return env.clock.instant().getEpochSecond();
    }

    private void pass(long seconds) {
        env.clock.now = env.clock.now.plusSeconds(seconds);
    }

    /** Google 로그인 한 번의 refresh. 계정이 없으면 가입 확인까지 끝낸다. uid가 null이면 연결 없는 웹 로그인이다. */
    private String googleRefresh(String uid) throws Exception {
        String[] nonce = new String[1];
        var google = new GoogleOidcLoginService(new DynamoOAuthStateAdapter(env.db, IDENTITY), (code, verifier, redirect) ->
                new GoogleIdToken("https://accounts.google.com", "sub-1", "google-client", "google-client", nonce[0], EMAIL, true,
                        now() + 600, now(), null, null),
                GoogleAccessPolicy.open(),
                new DynamoGoogleAccountAdapter(env.db, IDENTITY, STATUS, env.clock, keyer(), 0, true), services.session(), signup, env.clock,
                "google-client", "https://api.example.test/callback", 10);
        var started = google.start(uid == null ? null : new ConsentEntry("client-42", uid, BINDING, "read write"));
        nonce[0] = param(started.authorizationUrl(), "nonce");
        var done = google.complete("code", param(started.authorizationUrl(), "state"), null, started.bindingCookie());
        if (done instanceof ConfirmRequired confirm) {
            var response = mvc.perform(post(DevAiGoogleSignupController.CONFIRM).header("Origin", ORIGIN).with(this::from)
                    .cookie(new Cookie(DevAiGoogleSignupController.COOKIE, confirm.pendingCookie())).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"}")).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            return response.getHeaders("Set-Cookie").stream().filter(c -> c.startsWith("__Secure-devai_refresh="))
                    .map(c -> c.substring(c.indexOf('=') + 1, c.indexOf(';'))).findFirst().orElseThrow();
        }
        return ((Succeeded) done).refreshToken();
    }

    private String google(String uid) throws Exception {
        return ((RefreshSuccess) services.session().refresh(googleRefresh(uid))).access().value();
    }

    /** 요청마다 다른 주소를 쓴다. 주소별 요청 제한은 여기서 시험하는 대상이 아니다. */
    private org.springframework.mock.web.MockHttpServletRequest from(org.springframework.mock.web.MockHttpServletRequest request) {
        int next = address.incrementAndGet();
        request.setRemoteAddr("10.1." + next / 250 + "." + (next % 250 + 1));
        return request;
    }

    private String send(String path, String bearer, String origin, String json) throws Exception {
        var request = post(path).header("Origin", origin).with(this::from).contentType(MediaType.APPLICATION_JSON).content(json);
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        if (origin.equals(ORIGIN)) {
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            assertThat(response.getHeader("Access-Control-Allow-Credentials")).isNull();
        }
        return response.getStatus() + " " + response.getContentAsString();
    }

    private static String json(String client, String uid) {
        return "{\"clientId\":\"" + client + "\",\"interactionUid\":\"" + uid + "\"}";
    }

    private String request(String access, String client, String uid) throws Exception {
        return send(REQUEST, access, ORIGIN, json(client, uid));
    }

    private String request(String access) throws Exception {
        return request(access, "client-42", "uid-A");
    }

    private String confirm(String access, String client, String uid, String code) throws Exception {
        return send(CONFIRM, access, ORIGIN, "{\"clientId\":\"" + client + "\",\"interactionUid\":\"" + uid + "\",\"code\":\"" + code + "\"}");
    }

    private String confirm(String access, String code) throws Exception {
        return confirm(access, "client-42", "uid-A", code);
    }

    private String token(String access, String client, String uid) throws Exception {
        return send(BASE + "consent/token", access, ORIGIN, json(client, uid).replace("}", ",\"scope\":\"read write\"}"));
    }

    private String consentToken(String access) throws Exception {
        String issued = token(access, "client-42", "uid-A");
        assertThat(issued).startsWith("200 ");
        return JSON.readTree(issued.substring(4)).get("consentToken").asString();
    }

    private String consent(String access, String client, String uid, String consentToken) throws Exception {
        return send(BASE + "consent/confirm", access, ORIGIN, json(client, uid).replace("}",
                ",\"bindingHash\":\"" + BINDING + "\",\"consentToken\":\"" + consentToken + "\",\"scope\":\"read write\"}"));
    }

    private String consent(String access, String consentToken) throws Exception {
        return consent(access, "client-42", "uid-A", consentToken);
    }

    private int mails() {
        return mailbox.sentTo(EMAIL).size();
    }

    private String lastCode() {
        return mailbox.sentTo(EMAIL).get(mails() - 1).code();
    }

    private static String other(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    private void verified(String access) throws Exception {
        assertThat(request(access)).startsWith("200 {").contains("\"maskedEmail\":\"p***@gmail.com\"", "\"expiresIn\":300", "\"resendAfter\":60");
        assertThat(confirm(access, lastCode())).isEqualTo(VERIFIED);
    }

    private List<Map<String, AttributeValue>> rows(String skPrefix) {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().startsWith(skPrefix)).toList();
    }

    private long audits(String action) {
        return rows("AUDIT#").stream().filter(i -> i.get("action").s().equals(action)).count();
    }

    private void set(String skPrefix, String attribute, AttributeValue value) {
        var row = rows(skPrefix).getFirst();
        env.db.setAttribute(IDENTITY, Map.of("pk", row.get("pk"), "sk", row.get("sk")), attribute, value);
    }

    private long consumedTokens() {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("CONSENT#") && i.containsKey("consumedAt")).count();
    }

    private UUID account() {
        return UUID.fromString(env.db.item(IDENTITY, Map.of("pk", s("EXT#google#sub-1"), "sk", s("OWNER"))).get("accountId").s());
    }

    private String forged(Map<String, Object> claims) {
        return forged(account(), claims);
    }

    private String forged(UUID account, Map<String, Object> claims) {
        return Jwts.builder().issuer("urn:test:issuer").audience().single("test-audience").subject(account.toString())
                .id(UUID.randomUUID().toString()).issuedAt(Date.from(env.clock.now)).expiration(Date.from(env.clock.now.plusSeconds(1800)))
                .claims(claims).signWith(Keys.hmacShaKeyFor(env.signingKey), Jwts.SIG.HS256).compact();
    }

    private <T> List<T> together(List<Callable<T>> calls) throws Exception {
        var barrier = new CyclicBarrier(calls.size());
        try (var pool = Executors.newFixedThreadPool(calls.size())) {
            List<Future<T>> running = new ArrayList<>();
            for (Callable<T> call : calls) {
                running.add(pool.submit(() -> {
                    barrier.await();
                    return call.call();
                }));
            }
            List<T> out = new ArrayList<>();
            for (Future<T> one : running) {
                out.add(one.get());
            }
            return out;
        }
    }

    // ---- 전체 흐름 -------------------------------------------------------------------

    /** M-T32, M-T35, M-T39, M-T51, M-T59. 신규 가입 직후와 기존 계정의 로그인이 같다. */
    @Test
    void aGoogleUserConnectsAfterConfirmingTheCodeAndNothingSensitiveIsKept(CapturedOutput output) {
        with(() -> {
            for (int round = 0; round < 2; round++) {
                String refresh = googleRefresh("uid-A" + round);
                var session = (RefreshSuccess) services.session().refresh(refresh);
                String access = session.access().value();
                String client = "client-42";
                String uid = "uid-A" + round;
                assertThat(token(access, client, uid)).isEqualTo(NEEDS_CONFIRMATION);
                assertThat(request(access, client, uid)).startsWith("200 ").doesNotContain(EMAIL);
                String code = lastCode();
                assertThat(code).matches("[0-9]{6}");
                assertThat(mailbox.sentTo(EMAIL).get(round).appName()).isEqualTo("Test App");
                assertThat(token(access, client, uid)).as("코드를 보낸 것은 확인이 아니다").isEqualTo(NEEDS_CONFIRMATION);
                assertThat(confirm(access, client, uid, code)).isEqualTo(VERIFIED);
                assertThat(confirm(access, client, uid, code)).as("코드는 한 번만").isEqualTo(INVALID);
                assertThat(request(access, client, uid)).isEqualTo(VERIFIED);

                String renewed = ((RefreshSuccess) services.session().refresh(session.refreshToken())).access().value();
                for (int again = 0; again < 2; again++) {
                    String issued = token(renewed, client, uid);
                    assertThat(issued).startsWith("200 ");
                    String consentToken = JSON.readTree(issued.substring(4)).get("consentToken").asString();
                    assertThat(consent(renewed, client, uid, consentToken)).startsWith("200 {\"nonce\"");
                }
                assertThat(mails()).isEqualTo(round + 1);

                assertThat(rows("CONNECTCHECK#").toString() + rows("AUDIT#") + rows("CONNECTSENDS") + rows("CONNECTATTEMPTS"))
                        .doesNotContain(uid, code, EMAIL);
                assertThat(output.getAll()).doesNotContain(uid, code, EMAIL, rows("CONNECTCHECK#").getFirst().get("codeHash").s(),
                        rows("CONNECTCHECK#").getFirst().get("loginRef").s());
            }
            assertThat(rows("LOGINUSE#")).as("비밀번호 로그인에만 쓰는 기록이다").isEmpty();
            assertThat(rows("SESSION")).allSatisfy(row -> assertThat(row).doesNotContainKey("authenticatedAt"));
            assertThat(env.db.itemCount(HANDOFF)).isEqualTo(4);
            assertThat(audits("DEV_AI_CONNECT_CODE_SENT")).isEqualTo(2);
            assertThat(audits("DEV_AI_CONNECT_CODE_VERIFIED")).isEqualTo(2);
            assertThat(rows("AUDIT#").stream().filter(i -> i.get("action").s().startsWith("DEV_AI_CONNECT"))).allSatisfy(row ->
                    assertThat(row).containsOnlyKeys("pk", "sk", "action", "at", "result", "entry", "clientId"));
        });
    }

    @Test
    void theRowIsKeptOneDayPastTheLastMomentItCanMatter() {
        with(() -> {
            verified(google("uid-A"));
            assertThat(rows("CONNECTCHECK#")).singleElement().satisfies(row -> {
                assertThat(row).containsOnlyKeys("pk", "sk", "clientId", "loginRef", "codeHash", "codeExpiresAt", "attempts", "sends",
                        "lastSentAt", "verifiedAt", "ttl");
                assertThat(row.get("ttl").n()).isEqualTo(Long.toString(now() + 300 + 600 + 86_400));
            });
            for (String counter : new String[] {"CONNECTSENDS", "CONNECTATTEMPTS"}) {
                assertThat(rows(counter)).singleElement()
                        .satisfies(row -> assertThat(Long.parseLong(row.get("ttl").n())).isGreaterThanOrEqualTo(now() + 86_400));
            }
        });
    }

    // ---- 로그인 방법과 묶음 -------------------------------------------------------------

    /** M-T20, M-T40, M-T43. */
    @Test
    void onlyAGoogleLoginOfThisConnectionRequestMayAskForACode() {
        with(() -> {
            String web = google(null);
            String elsewhere = google("uid-B");
            long now = now();
            Map<String, Object> password = Map.of("login_method", "password", "login_at", now, "login_interaction", "uid-A", "login_ref", "r");
            List<String> refused = List.of(web, elsewhere,
                    forged(Map.of("login_at", now, "login_interaction", "uid-A", "login_ref", "r", "login_completed_at", now)),
                    forged(Map.of("login_method", "passkey", "login_at", now, "login_interaction", "uid-A", "login_ref", "r", "login_completed_at", now)),
                    forged(Map.of("login_method", "google", "login_interaction", "uid-A", "login_completed_at", now)),
                    forged(Map.of("login_method", "password", "login_interaction", "uid-A", "login_ref", "r")));
            for (String access : refused) {
                assertThat(request(access)).isEqualTo(NEEDS_LOGIN);
                assertThat(confirm(access, "123456")).isEqualTo(NEEDS_LOGIN);
                assertThat(token(access, "client-42", "uid-A")).isEqualTo(NEEDS_LOGIN);
                assertThat(consent(access, "x".repeat(43))).isEqualTo(NEEDS_LOGIN);
            }
            assertThat(request(forged(password))).isEqualTo(NEEDS_LOGIN);
            assertThat(confirm(forged(password), "123456")).isEqualTo(NEEDS_LOGIN);
            assertThat(consent(forged(password), consentToken(forged(password)))).as("발급과 확정의 Access가 다르다")
                    .isEqualTo("403 {\"error\":\"CSRF_INVALID\"}");
            String email = forged(password);
            assertThat(consent(email, consentToken(email))).startsWith("200 ");
            assertThat(mails()).isZero();
            assertThat(rows("CONNECTCHECK#")).isEmpty();
        });
    }

    /** M-T31, M-T41, M-T54. */
    @Test
    void aConfirmationServesOneLoginOneConnectionRequestAndOneApp() {
        with(() -> {
            String access = google("uid-A");
            assertThat(request(access)).startsWith("200 ");
            String code = lastCode();
            String again = google("uid-A");
            assertThat(confirm(again, code)).as("같은 계정의 다른 로그인").isEqualTo(INVALID);
            assertThat(confirm(access, "client-43", "uid-A", code)).as("다른 앱").isEqualTo(INVALID);
            assertThat(request(again)).isEqualTo(RESTART);
            assertThat(request(access, "client-43", "uid-A")).isEqualTo(RESTART);
            assertThat(confirm(access, code)).isEqualTo(VERIFIED);

            String consentToken = consentToken(access);
            assertThat(request(again)).isEqualTo(RESTART);
            assertThat(token(again, "client-42", "uid-A")).isEqualTo(NEEDS_CONFIRMATION);
            assertThat(token(access, "client-43", "uid-A")).isEqualTo(NEEDS_CONFIRMATION);
            assertThat(consent(access, "client-42", "uid-B", consentToken)).isEqualTo(NEEDS_LOGIN);
            assertThat(consent(again, consentToken)).as("다른 Access의 동의 토큰").isEqualTo("403 {\"error\":\"CSRF_INVALID\"}");
            assertThat(consumedTokens()).isZero();
            assertThat(env.db.itemCount(HANDOFF)).isZero();
            assertThat(consent(access, consentToken)).startsWith("200 ");

            pass(60);
            String next = google("uid-B");
            assertThat(request(next, "client-42", "uid-B")).as("새 연결 요청은 정상이다").startsWith("200 ");
            assertThat(mails()).isEqualTo(2);
        });
    }

    // ---- 시간 --------------------------------------------------------------------------

    /** M-T42, M-T46, M-T54, M-T55(코드 요청). 경계의 앞뒤 1초를 본다. */
    @Test
    void theCodeTheLoginAndTheConfirmationHaveTheirOwnLimits() {
        with(() -> {
            String access = google("uid-A");
            pass(600);
            assertThat(request(access)).startsWith("200 ");
            pass(299);
            assertThat(confirm(access, lastCode())).isEqualTo(VERIFIED);
            String consentToken = consentToken(access);
            pass(300);
            String late = consentToken(access);
            pass(300);
            assertThat(request(access)).isEqualTo(VERIFIED);
            assertThat(consent(access, consentToken)).as("동의 토큰 자체의 만료").isEqualTo("403 {\"error\":\"CSRF_INVALID\"}");
            String last = consentToken(access);
            pass(1);
            assertThat(consent(access, last)).isEqualTo(NEEDS_CONFIRMATION);
            assertThat(token(access, "client-42", "uid-A")).isEqualTo(NEEDS_CONFIRMATION);
            assertThat(request(access)).isEqualTo(RESTART);
            assertThat(consent(access, late)).as("토큰과 확인이 모두 지났으면 토큰 거부").isEqualTo("403 {\"error\":\"CSRF_INVALID\"}");
            assertThat(consumedTokens()).isZero();
            assertThat(mails()).isEqualTo(1);

            String second = google("uid-B");
            assertThat(request(second, "client-42", "uid-B")).startsWith("200 ");
            pass(300);
            assertThat(confirm(second, "client-42", "uid-B", lastCode())).isEqualTo(INVALID);
            pass(301);
            assertThat(request(second, "client-42", "uid-B")).isEqualTo(NEEDS_LOGIN);
            assertThat(request(forged(Map.of("login_method", "google", "login_interaction", "uid-C", "login_ref", "r")), "client-42", "uid-C"))
                    .isEqualTo(NEEDS_LOGIN);
            assertThat(mails()).isEqualTo(2);
        });
    }

    /** M-T46의 허용 쪽: 확인 뒤 600초에는 확정까지 된다. */
    @Test
    void consentSixHundredSecondsAfterTheConfirmationIsAllowed() {
        with(() -> {
            String access = google("uid-A");
            verified(access);
            pass(600);
            assertThat(consent(access, consentToken(access))).startsWith("200 ");
        });
    }

    /** M-T55(연결 해제), M-T57, M-T58의 서버 부분. */
    @Test
    void aGoogleUserDisconnectsOnlyRightAfterLoggingIn() {
        with(() -> {
            String access = google(null);
            pass(600);
            assertThat(disconnect(access)).startsWith("200 ");
            pass(1);
            assertThat(disconnect(access)).isEqualTo(NEEDS_LOGIN);
            assertThat(disconnect(forged(Map.of("login_method", "google", "login_at", now())))).isEqualTo(NEEDS_LOGIN);
            assertThat(disconnect(forged(Map.of("login_method", "password", "login_at", now() - 1700)))).startsWith("200 ");
            assertThat(disconnect(forged(Map.of()))).as("값이 없는 이전 Access의 해제는 그대로다").startsWith("200 ");
        });
    }

    private String disconnect(String access) throws Exception {
        return send(BASE + "disconnect/handoff", access, ORIGIN, "{\"clientId\":\"client-42\",\"disconnectKey\":\"key-" + UUID.randomUUID()
                + "\",\"bindingHash\":\"" + BINDING + "\",\"interactionUid\":\"uid-D\"}");
    }

    /** M-T57, M-T58의 서버 부분: Google 세션의 갱신에만 가린 이메일이 있다. */
    @Test
    void onlyAGoogleSessionRefreshShowsTheMaskedEmail() {
        with(() -> {
            assertThat(refresh(googleRefresh(null))).startsWith("200 ").contains("\"maskedEmail\":\"p***@gmail.com\"").doesNotContain(EMAIL);

            services.signup().signup("mail.user", "mail@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("mail.user");
            services.verification().confirm("mail.user", DevMailboxes.of(services).peek("mail@example.com").orElseThrow());
            var login = (LoginSuccess) services.session().login("mail.user", "correct-horse");
            assertThat(refresh(login.refreshToken())).startsWith("200 ").doesNotContain("maskedEmail");

            String opened = googleRefresh(null);
            env.db.remove(IDENTITY, Map.of("pk", s("ACCT#" + account()), "sk", s("PROFILE")));
            assertThat(refresh(opened)).as("표시할 값이 없어도 갱신은 된다").startsWith("200 ").doesNotContain("maskedEmail");
        });
    }

    private String refresh(String token) throws Exception {
        var response = mvc.perform(post(BASE + "session/refresh").header("Origin", ORIGIN).with(this::from).contentType(MediaType.APPLICATION_JSON).content("{}")
                .cookie(new Cookie("__Secure-devai_refresh", token))).andReturn().getResponse();
        return response.getStatus() + " " + response.getContentAsString();
    }

    // ---- 횟수 --------------------------------------------------------------------------

    /** M-T45: 연결 요청의 다섯 번을 다 쓰면 맞는 코드도, 새 코드도 받지 않는다. */
    @Test
    void fiveAttemptsPerConnectionRequestAndAResendDoesNotRestoreThem() {
        with(() -> {
            String access = google("uid-A");
            assertThat(request(access)).startsWith("200 ");
            for (int i = 0; i < 3; i++) {
                assertThat(confirm(access, other(lastCode()))).isEqualTo(INVALID);
            }
            pass(60);
            assertThat(request(access)).startsWith("200 ");
            String code = lastCode();
            for (int i = 0; i < 2; i++) {
                assertThat(audits("DEV_AI_CONNECT_CODE_LOCKED")).isZero();
                assertThat(confirm(access, other(code))).isEqualTo(INVALID);
            }
            for (int i = 0; i < 2; i++) {
                assertThat(confirm(access, code)).isEqualTo(LIMITED);
            }
            pass(60);
            assertThat(request(access)).isEqualTo(LIMITED);
            assertThat(mails()).isEqualTo(2);
            assertThat(audits("DEV_AI_CONNECT_CODE_LOCKED")).isEqualTo(1);
            assertThat(token(access, "client-42", "uid-A")).isEqualTo(NEEDS_CONFIRMATION);
        });
    }

    /** M-T45: 이메일의 하루 20번은 연결 요청을 새로 시작해도 이어진다. 하루가 지나면 풀린다. */
    @Test
    void twentyAttemptsPerEmailPerDayAcrossConnectionRequests() {
        with(() -> {
            String access = google("uid-A");
            assertThat(request(access)).startsWith("200 ");
            assertThat(confirm(access, other(lastCode()))).isEqualTo(INVALID);
            set("CONNECTATTEMPTS", "attemptCount", n(19));
            assertThat(confirm(access, other(lastCode()))).isEqualTo(INVALID);
            assertThat(confirm(access, lastCode())).as("맞는 코드도 비교하지 않는다").isEqualTo(LIMITED);
            assertThat(audits("DEV_AI_CONNECT_CODE_LOCKED")).isEqualTo(1);
            pass(60);
            String next = google("uid-B");
            assertThat(request(next, "client-42", "uid-B")).isEqualTo(LIMITED);
            assertThat(mails()).isEqualTo(1);
            pass(86_400);
            verifiedFor(google("uid-C"), "uid-C");
        });
    }

    private void verifiedFor(String access, String uid) throws Exception {
        assertThat(request(access, "client-42", uid)).startsWith("200 ");
        assertThat(confirm(access, "client-42", uid, lastCode())).isEqualTo(VERIFIED);
    }

    /** M-T49, M-T50. */
    @Test
    void mailIsLimitedByGapByConnectionRequestAndByDayAndSeparatelyFromSignupMail() {
        with(() -> {
            String access = google("uid-A");
            env.db.putRaw(IDENTITY, Map.of("pk", s("EMAIL#" + keyer().indexKey(EMAIL)), "sk", s("CODESENDS"),
                    "windowStart", n(now()), "attemptCount", n(1000), "ttl", n(now() + 86_400)));
            assertThat(request(access)).as("가입 메일 한도와 무관하다").startsWith("200 ");
            String first = lastCode();
            pass(59);
            assertThat(request(access)).isEqualTo(LIMITED);
            for (int sent = 2; sent <= 3; sent++) {
                pass(60);
                assertThat(request(access)).startsWith("200 ");
                assertThat(mails()).isEqualTo(sent);
            }
            if (!first.equals(lastCode())) {
                assertThat(confirm(access, first)).as("새 코드가 나오면 이전 코드는 무효다").isEqualTo(INVALID);
            }
            pass(60);
            assertThat(request(access)).as("연결 요청의 네 번째").isEqualTo(LIMITED);

            set("CONNECTSENDS", "attemptCount", n(9));
            assertThat(request(google("uid-B"), "client-42", "uid-B")).startsWith("200 ");
            assertThat(request(google("uid-C"), "client-42", "uid-C")).as("하루 11번째").isEqualTo(LIMITED);
            assertThat(mails()).isEqualTo(4);
            assertThat(rows("CODESENDS")).singleElement().satisfies(row -> assertThat(row.get("attemptCount").n()).isEqualTo("1000"));
        });
    }

    // ---- 동시성 -------------------------------------------------------------------------

    /** M-T47, M-T48. */
    @Test
    void concurrentUseSendsOneMailAndConfirmsOnce() {
        with(() -> {
            for (int round = 0; round < 8; round++) {
                String uid = "uid-" + round;
                String access = google(uid);
                int before = mails();
                Callable<String> ask = () -> request(access, "client-42", uid);
                assertThat(together(List.of(ask, ask, ask))).filteredOn(r -> r.startsWith("200 ")).hasSize(1);
                assertThat(mails()).isEqualTo(before + 1);

                String code = lastCode();
                Callable<String> use = () -> confirm(access, "client-42", uid, code);
                pass(60);
                List<String> results = together(List.of(use, use, ask));
                long confirmed = results.subList(0, 2).stream().filter(VERIFIED::equals).count();
                assertThat(confirmed).isLessThanOrEqualTo(1);
                assertThat(audits("DEV_AI_CONNECT_CODE_VERIFIED")).isEqualTo(round + confirmed);
                if (confirmed == 0) {
                    // 재발송이 먼저였다. 새 코드 하나만 쓸 수 있다.
                    assertThat(mails()).isEqualTo(before + 2);
                    assertThat(confirm(access, "client-42", uid, lastCode())).isEqualTo(VERIFIED);
                }
                assertThat(token(access, "client-42", uid)).as("확인 기록은 지워지지 않는다").startsWith("200 ");
                set("CONNECTSENDS", "attemptCount", n(1));
                set("CONNECTATTEMPTS", "attemptCount", n(1));
            }
        });
    }

    /** M-T52: 발급 뒤 확인이 무효가 되면 확정이 아무것도 바꾸지 않는다. */
    @Test
    void theConfirmationIsCheckedAgainAtTheMomentOfConsent() {
        with(() -> {
            String access = google("uid-A");
            verified(access);
            String consentToken = consentToken(access);
            AttributeValue verifiedAt = rows("CONNECTCHECK#").getFirst().get("verifiedAt");
            set("CONNECTCHECK#", "verifiedAt", n(now() - 601));
            assertThat(consent(access, consentToken)).isEqualTo(NEEDS_CONFIRMATION);
            assertThat(consent(access, "x".repeat(43))).as("토큰도 어긋나면 토큰 거부다").isEqualTo("403 {\"error\":\"CSRF_INVALID\"}");
            assertThat(consumedTokens()).isZero();
            assertThat(env.db.itemCount(HANDOFF)).isZero();
            set("CONNECTCHECK#", "verifiedAt", verifiedAt);
            assertThat(consent(access, consentToken)).startsWith("200 ");
        });
    }

    // ---- 요청 형식, 자격, 폐기 시각 ----------------------------------------------------------

    @Test
    void malformedRequestsForeignOriginsAndUnknownAppsAreRefusedBeforeAnything() {
        with(() -> {
            String access = google("uid-A");
            String bad = "400 {\"error\":\"INVALID_REQUEST\"}";
            for (String body : new String[] {"{}", "[]", "no", "{\"clientId\":\"client-42\"}", json("client-42", "a b"), json("client-99", "uid-A"),
                    "{\"clientId\":42,\"interactionUid\":\"uid-A\"}",
                    "{\"clientId\":\"client-42\",\"interactionUid\":\"uid-A\",\"email\":\"x@example.com\"}"}) {
                assertThat(send(REQUEST, access, ORIGIN, body)).isEqualTo(bad);
            }
            for (String code : new String[] {"", "12345", "1234567", "12345a", " 12345", "１２３４５６"}) {
                assertThat(confirm(access, code)).isEqualTo(bad);
            }
            assertThat(send(CONFIRM, access, ORIGIN, "{\"clientId\":\"client-42\",\"interactionUid\":\"uid-A\",\"code\":123456}")).isEqualTo(bad);
            assertThat(confirm(access, "client-99", "uid-A", "123456")).isEqualTo(bad);
            assertThat(send(REQUEST, access, "https://other.example.test", json("client-42", "uid-A"))).startsWith("403 ");
            assertThat(send(REQUEST, null, ORIGIN, json("client-42", "uid-A"))).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
            assertThat(mails()).isZero();
            assertThat(rows("CONNECTCHECK#")).isEmpty();
        });
    }

    /** 부록 P.6: 두 폐기 시각 가운데 하나라도 발급 시각 이후면 401이다. 자격이 없으면 403이다. */
    @Test
    void theCodeRoutesFollowTheRevocationTimesAndTheEntitlement() {
        with(() -> {
            String access = google("uid-A");
            Map<String, AttributeValue> status = Map.of("accountId", s(account().toString()));
            for (String marker : new String[] {"revokedAfter", "mcpRevokedAfter"}) {
                env.db.setAttribute(STATUS, status, marker, n(now()));
                assertThat(request(access)).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
                assertThat(confirm(access, "123456")).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
                env.db.setAttribute(STATUS, status, marker, n(now() - 1));
            }
            assertThat(request(access)).startsWith("200 ");
            env.db.setAttribute(STATUS, status, "devAiAccess", s("REVOKED"));
            assertThat(confirm(access, lastCode())).isEqualTo("403 {\"error\":\"DEV_AI_NOT_GRANTED\"}");
        });
    }

    @Test
    void theRoutesDoNotExistWhileGoogleLoginIsOff() {
        env.runner(ON).withPropertyValues("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED=false")
                .withUserConfiguration(DevAiConsentHttpConfiguration.class).run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(DevAiConnectCodeService.class).doesNotHaveBean(DevConnectCodeMailbox.class);
                    assertThat(context.getBeanNamesForType(Object.class)).noneMatch(name -> name.toLowerCase().contains("connectcode"));
                });
    }

    // ---- 주소별 제한 -----------------------------------------------------------------

    private MockHttpServletResponse sendFrom(String remote, String path, String access, String json) throws Exception {
        return mvc.perform(post(path).header("Origin", ORIGIN).header("Authorization", "Bearer " + access)
                .contentType(MediaType.APPLICATION_JSON).content(json).with(request -> {
                    request.setRemoteAddr(remote);
                    return request;
                })).andReturn().getResponse();
    }

    /** 두 경로는 한도가 같지만 따로 센다. 한도에 닿기 전의 답은 연결 확인 자체의 답이다. */
    @Test
    void 연결_확인_두_경로는_주소마다_60초에_30번까지_받고_창이_지나면_다시_받는다() {
        with(() -> {
            String access = google("uid-A");
            pass(60 - now() % 60);
            String code = "{\"clientId\":\"client-42\",\"interactionUid\":\"uid-A\",\"code\":\"000000\"}";
            for (String path : List.of(REQUEST, CONFIRM)) {
                String body = path.equals(REQUEST) ? json("client-42", "uid-A") : code;
                for (int i = 1; i <= 30; i++) {
                    var answer = sendFrom("203.0.113.7", path, access, body);
                    assertThat(answer.getStatus()).as(path + " " + i).isIn(200, 403, 429);
                    assertThat(answer.getContentAsString()).as(path + " " + i).doesNotContain("RATE_LIMITED");
                }
                pass(20);
                var limited = sendFrom("203.0.113.7", path, access, body);
                assertThat(limited.getStatus()).isEqualTo(429);
                assertThat(limited.getContentAsString()).isEqualTo("{\"error\":\"RATE_LIMITED\"}");
                assertThat(limited.getHeader("Retry-After")).isEqualTo("40");
                assertThat(limited.getHeader("Access-Control-Expose-Headers")).isEqualTo("Retry-After");
                assertThat(sendFrom("198.51.100.9", path, access, body).getContentAsString()).doesNotContain("RATE_LIMITED");
                pass(40);
                assertThat(sendFrom("203.0.113.7", path, access, body).getContentAsString()).doesNotContain("RATE_LIMITED");
                pass(60);
            }
        });
    }

    // ---- 장애 ---------------------------------------------------------------------------

    private String failing;
    private int skip;

    /** 이름이 {@link #failing}인 호출을 {@link #skip}번 지난 뒤 실패시킨다. */
    private DynamoDbClient flaky() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals(failing) && skip-- == 0) {
                        throw InMemoryDynamoDb.sdkFailure("store down");
                    }
                    try {
                        return method.invoke(env.db, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private DevAiConnectCodeService service(ConnectCodeMailer mailer) {
        return new DevAiConnectCodeService(new DynamoConnectCodeStore(flaky(), IDENTITY, keyer(), 0), new HmacConnectCodeHasher(keyer()), mailer, env.clock);
    }

    /** M-T45, M-T53: 횟수를 올리지 못하거나 확인을 쓰지 못하면 맞는 코드도 확인되지 않는다. */
    @Test
    void aStoreFailureNeverConfirms() {
        with(() -> {
            google("uid-A");
            LoginEvidence login = LoginEvidence.google(now(), "uid-A", "ref-1");
            var service = service(mailbox);
            for (String[] fault : new String[][] {{"getItem", "0"}, {"putItem", "0"}, {"updateItem", "0"}}) {
                failing = fault[0];
                skip = Integer.parseInt(fault[1]);
                assertThatThrownBy(() -> service.request(account(), login, "client-42", "uid-A", "Test App"))
                        .isInstanceOf(AccountStatusStoreException.class);
                assertThat(mails()).isZero();
            }
            failing = null;
            assertThat(service.request(account(), login, "client-42", "uid-A", "Test App")).isInstanceOf(DevAiConnectCodeService.Sent.class);
            String code = lastCode();
            for (String[] fault : new String[][] {{"getItem", "0"}, {"updateItem", "0"}, {"updateItem", "1"}, {"transactWriteItems", "0"}}) {
                failing = fault[0];
                skip = Integer.parseInt(fault[1]);
                assertThatThrownBy(() -> service.confirm(account(), login, "client-42", "uid-A", code))
                        .as(String.join(" ", fault)).isInstanceOf(AccountStatusStoreException.class);
                assertThat(rows("CONNECTCHECK#").getFirst()).doesNotContainKey("verifiedAt");
            }
            failing = null;
            assertThat(service.confirm(account(), login, "client-42", "uid-A", code)).isInstanceOf(DevAiConnectCodeService.Verified.class);
            assertThat(audits("DEV_AI_CONNECT_CODE_VERIFIED")).isEqualTo(1);
        });
    }

    /** M-T53: 메일이 실패하면 503이고 발송 감사가 없다. 발송 감사만 실패하면 결과는 그대로다. 웹 사용은 계속된다. */
    @Test
    void aMailFailureIsUnavailableAndAnAuditFailureIsOnlyLogged() {
        with(() -> {
            String refresh = googleRefresh("uid-A");
            LoginEvidence login = LoginEvidence.google(now(), "uid-A", "ref-1");
            assertThat(service((email, app, code, ttl) -> {
                throw new SendFailedException("mail send failed");
            }).request(account(), login, "client-42", "uid-A", "Test App")).isEqualTo(Refused.UNAVAILABLE);
            assertThat(audits("DEV_AI_CONNECT_CODE_SENT")).isZero();
            assertThat(services.session().refresh(refresh)).isInstanceOf(RefreshSuccess.class);

            pass(60);
            failing = "putItem";
            skip = 0;
            assertThat(service(mailbox).request(account(), login, "client-42", "uid-A", "Test App")).isInstanceOf(DevAiConnectCodeService.Sent.class);
            assertThat(audits("DEV_AI_CONNECT_CODE_SENT")).isZero();
        });
    }

    @Test
    void theStoreBeingDownAnswersUnavailableOnEveryConsentRoute() {
        with(() -> {
            String access = google("uid-A");
            env.failReads.set(true);
            for (String answer : new String[] {request(access), confirm(access, "123456"), token(access, "client-42", "uid-A")}) {
                assertThat(answer).startsWith("503 ");
            }
        });
    }

    /** M-T44: 같은 숫자라도 용도가 다르면 해시가 다르다. 가입 인증 코드의 해시로는 확인되지 않는다. */
    @Test
    void aSignupCodeIsNeverAConnectCode() {
        with(() -> {
            String access = google("uid-A");
            assertThat(request(access)).startsWith("200 ");
            set("CONNECTCHECK#", "codeHash", s(keyer().hash(account(), lastCode())));
            assertThat(confirm(access, lastCode())).isEqualTo(INVALID);
        });
    }

    /** 비밀번호 재설정 코드와 연결 확인 코드는 저장된 해시를 서로 바꿔 넣어도 통하지 않는다(부록 M.7.3·P.4). */
    @Test
    void aPasswordResetCodeAndAConnectCodeNeverServeEachOther() {
        env.runner(ON).withPropertyValues("platform.identity.dev-ai-auth.password-reset.enabled=true",
                "platform.identity.dev-ai-auth.password-reset.daily-mail-limit=100")
                .withUserConfiguration(DevAiConsentHttpConfiguration.class, DevAiPasswordResetConfiguration.class,
                        DevAiPasswordResetHttpConfiguration.class).run(context -> {
                    assertThat(context).hasNotFailed();
                    mvc = DevAiDisconnectDynamoFlowTest.mvc(context);
                    services = DevMailboxes.services(context);
                    mailbox = context.getBean(DevConnectCodeMailbox.class);
                    String email = "mail@example.com";
                    services.signup().signup("mail.user", email, "correct-horse", DevMailboxes.AGREED);
                    services.verification().request("mail.user");
                    services.verification().confirm("mail.user", DevMailboxes.of(services).peek(email).orElseThrow());
                    UUID account = UUID.fromString(env.db.item(IDENTITY, Map.of("pk", s("LOGIN#mail.user"), "sk", s("OWNER"))).get("accountId").s());
                    String access = forged(account, Map.of("login_method", "google", "login_interaction", "uid-A", "login_ref", "r",
                            "login_completed_at", now()));

                    assertThat(request(access)).startsWith("200 ");
                    String connectCode = mailbox.sentTo(email).getFirst().code();
                    assertThat(send(BASE + "password-reset/request", null, ORIGIN, "{\"email\":\"" + email + "\"}")).startsWith("202 ");
                    String resetCode = context.getBean(DevPasswordResetMailbox.class).sentTo(email).getFirst().code();
                    AttributeValue connectHash = rows("CONNECTCHECK#").getFirst().get("codeHash");
                    AttributeValue resetHash = rows("PWRESETCODE").getFirst().get("codeHash");

                    set("CONNECTCHECK#", "codeHash", resetHash);
                    assertThat(confirm(access, resetCode)).isEqualTo(INVALID);
                    set("PWRESETCODE", "codeHash", connectHash);
                    assertThat(reset(email, connectCode)).isEqualTo(INVALID);

                    set("CONNECTCHECK#", "codeHash", connectHash);
                    set("PWRESETCODE", "codeHash", resetHash);
                    assertThat(confirm(access, connectCode)).isEqualTo(VERIFIED);
                    assertThat(reset(email, resetCode)).startsWith("200 ");
                    assertThat(rows("CONNECTATTEMPTS").getFirst().get("attemptCount").n()).as("시도 횟수도 따로 센다").isEqualTo("2");
                    assertThat(rows("PWRESETATTEMPTS").getFirst().get("attemptCount").n()).isEqualTo("2");
                    // 재설정하면 그 전에 받은 연결 확인도 쓸 수 없다. 이전 로그인이 폐기되기 때문이다.
                    assertThat(token(access, "client-42", "uid-A")).isEqualTo("401 {\"error\":\"UNAUTHENTICATED\"}");
                });
    }

    private String reset(String email, String code) throws Exception {
        return send(BASE + "password-reset/confirm", null, ORIGIN,
                "{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"newPassword\":\"new-battery-staple\"}");
    }

    /** 받는 주소는 이 계정이 소유한 확인된 이메일뿐이다. */
    @Test
    void mailGoesOnlyToAVerifiedEmailTheAccountOwns() {
        with(() -> {
            String access = google("uid-A");
            Map<String, AttributeValue> lock = Map.of("pk", s("EMAIL#" + keyer().indexKey(EMAIL)), "sk", s("OWNER"));
            env.db.setAttribute(IDENTITY, lock, "accountId", s(UUID.randomUUID().toString()));
            assertThat(request(access)).isEqualTo("503 {\"error\":\"unavailable\"}");
            assertThat(mails()).isZero();
        });
    }
}
