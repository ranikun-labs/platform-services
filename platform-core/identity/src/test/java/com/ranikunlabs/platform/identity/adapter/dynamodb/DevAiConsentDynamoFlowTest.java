package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiConsentTokenStoreConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiConsentHttpConfiguration;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.SecretKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * store=dynamodb에서 동의 확인 경로(G4 발급·G2 확정)가 Dev AI Access JWT로 인증되는지 확인한다. 서명 위조, aud 불일치, 만료,
 * alg 불일치, jti 없음, 토큰 없음은 401이고, 서명이 맞아도 계정이 SUSPENDED·REVOKED거나 회수 표식이 열려 있으면 403이다.
 * 정상 토큰이면 발급에서 확정까지 이어지고 핸드오프 레코드에 scope가 기록된다. 동의 토큰은 jti에 묶이므로 refresh 뒤에는 거부된다(DEC-155).
 */
class DevAiConsentDynamoFlowTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "acct-status";
    private static final String HANDOFF = "handoff";
    private static final String SIGNING_SECRET = "secret/signing";
    private static final String EMAIL_SECRET = "secret/email";
    private static final String ISSUER = "urn:test:issuer";
    private static final String AUDIENCE = "test-audience";
    private static final String ORIGIN = "https://fe.example.test";
    private static final String BINDING = "c".repeat(64);
    private static final String INTERACTION = "interaction-uid-0001";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Env {
        final MutableClock clock = new MutableClock(Instant.now());
        final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(
                IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId"), HANDOFF, List.of("nonceHash")));
        final byte[] signingKey = SecureTokenGenerator.bytes(48);
        final byte[] emailKey = SecureTokenGenerator.bytes(48);

        /** 이 시험의 조립: 운영에서는 IdentityAccountStatusConfiguration이 하는 일(핸드오프 서비스 Bean)을 직접 한다. */
        @Configuration(proxyBeanMethods = false)
        @EnableWebMvc
        @Import({DevAiAuthConfiguration.class, DevAiConsentTokenStoreConfiguration.class,
                DevAiAuthHttpConfiguration.class, DevAiConsentHttpConfiguration.class})
        static class Wiring {
            @Bean
            AccountStatusMirrorPort mirror(DynamoDbClient dynamo, Clock clock) {
                return new DynamoAccountStatusMirrorAdapter(dynamo, STATUS, clock);
            }

            @Bean
            IdentityBridgeHandoffService handoff(AccountStatusMirrorPort mirror, DynamoDbClient dynamo,
                                                 DynamoConsentConfirmTokenAdapter tokens, Clock clock) {
                return new IdentityBridgeHandoffService(mirror, new DynamoIdentityHandoffAdapter(dynamo, HANDOFF),
                        (ConsentConfirmTokenPort) tokens, (ConsentConfirmTokenIssuePort) tokens, clock, 30L,
                        new SecureRandom(), false);
            }
        }

        WebApplicationContextRunner runner() {
            LazySecretKeyProvider.SecretFetcher fetcher = id ->
                    new InMemorySecretFetcher().put(SIGNING_SECRET, signingKey).put(EMAIL_SECRET, emailKey).fetch(id);
            return new WebApplicationContextRunner()
                    .withUserConfiguration(Wiring.class)
                    .withBean(DynamoDbClient.class, () -> db)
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
                            "platform.identity.dev-ai-auth.issuer=" + ISSUER,
                            "platform.identity.dev-ai-auth.audience=" + AUDIENCE,
                            "platform.identity.dev-ai-auth.signing-secret-id=" + SIGNING_SECRET,
                            "platform.identity.dev-ai-auth.email-key-secret-id=" + EMAIL_SECRET,
                            "platform.identity.dev-ai-auth.email-key-id=k1",
                            "platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN,
                            "platform.identity.dev-ai-auth.sender=dev",
                            "platform.identity.dev-ai-auth.pending-window-seconds=86400",
                            "platform.identity.dev-ai-auth.code-ttl-seconds=600",
                            "platform.identity.dev-ai-auth.max-attempts=3",
                            "platform.identity.dev-ai-auth.resend-cooldown-seconds=1",
                            "platform.identity.dev-ai.consent-confirm.enabled=true",
                            "platform.identity.dev-ai.fe-origin=" + ORIGIN,
                            "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
                            "platform.identity.dev-ai.consent-clients[0].name=Test App",
                            "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write");
        }

        interface Body {
            void run(DevAiAuthServices services, MockMvc mvc, UUID account, String accessToken, String loginId) throws Exception;
        }

        /** 가입·인증·로그인을 끝낸 계정과 실제 Dev AI Access JWT로 본문을 실행한다. */
        void with(Body body) {
            runner().run(context -> {
                assertThat(context).hasNotFailed();
                DevAiAuthServices services = DevMailboxes.services(context);
                String loginId = "cons." + UUID.randomUUID().toString().substring(0, 8);
                String email = loginId + "@example.com";
                services.signup().signup(loginId, email, "correct-horse");
                services.verification().request(loginId);
                assertThat(services.verification().confirm(loginId, DevMailboxes.of(services).peek(email).orElseThrow()))
                        .isEqualTo(ConfirmOutcome.CONFIRMED);
                LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse", INTERACTION);
                UUID account = UUID.fromString(db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER")))
                        .get("accountId").s());
                try {
                    body.run(services, mvc(context), account, login.access().value(), loginId);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
        }

        String forge(UUID account, SecretKey key, String audience, long expiresInSeconds, boolean withJti, io.jsonwebtoken.security.SecureDigestAlgorithm<SecretKey, SecretKey> alg) {
            Instant now = clock.instant();
            var builder = Jwts.builder().issuer(ISSUER).audience().single(audience)
                    .subject(account.toString()).issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(expiresInSeconds)));
            if (withJti) {
                builder.id(UUID.randomUUID().toString());
            }
            return builder.signWith(key, alg).compact();
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static MockMvc mvc(ApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static MvcResult issue(MockMvc mvc, String bearer) throws Exception {
        var request = post("/api/v1/auth/dev-ai/consent/token").contentType(MediaType.APPLICATION_JSON).header("Origin", ORIGIN)
                .content("{\"clientId\":\"client-42\",\"interactionUid\":\"interaction-uid-0001\",\"scope\":\"read write\"}");
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return mvc.perform(request).andReturn();
    }

    private static MvcResult confirm(MockMvc mvc, String bearer, String consentToken) throws Exception {
        return mvc.perform(post("/api/v1/auth/dev-ai/consent/confirm").contentType(MediaType.APPLICATION_JSON)
                .header("Origin", ORIGIN).header("Authorization", "Bearer " + bearer)
                .content("{\"clientId\":\"client-42\",\"interactionUid\":\"interaction-uid-0001\",\"bindingHash\":\"" + BINDING
                        + "\",\"consentToken\":\"" + consentToken + "\",\"scope\":\"read write\"}")).andReturn();
    }

    @Test
    void validTokenIssuesAndConfirmsAndTheHandoffCarriesTheScope() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            MvcResult issued = issue(mvc, token);
            assertThat(issued.getResponse().getStatus()).isEqualTo(200);
            var body = JSON.readTree(issued.getResponse().getContentAsString());
            assertThat(body.get("client").get("name").asString()).isEqualTo("Test App");
            assertThat(body.get("client").get("scopes").asString()).isEqualTo("read write");
            MvcResult confirmed = confirm(mvc, token, body.get("consentToken").asString());
            assertThat(confirmed.getResponse().getStatus()).isEqualTo(200);
            var handoff = env.db.items(HANDOFF);
            assertThat(handoff).hasSize(1);
            assertThat(handoff.get(0).get("scope").s()).isEqualTo("read write");
            assertThat(handoff.get(0).get("accountId").s()).isEqualTo(account.toString());
            // 같은 토큰으로 다시 확정할 수 없다.
            assertThat(confirm(mvc, token, body.get("consentToken").asString()).getResponse().getStatus()).isEqualTo(403);
        });
    }

    @Test
    void forgedExpiredWrongAudienceWrongAlgorithmAndMissingJtiAreAllUnauthenticated() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            SecretKey good = Keys.hmacShaKeyFor(env.signingKey);
            SecretKey other = Keys.hmacShaKeyFor(SecureTokenGenerator.bytes(48));
            String forged = env.forge(account, other, AUDIENCE, 600, true, Jwts.SIG.HS256);
            String wrongAud = env.forge(account, good, "someone-else", 600, true, Jwts.SIG.HS256);
            String expired = env.forge(account, good, AUDIENCE, -3600, true, Jwts.SIG.HS256);
            String hs512 = env.forge(account, Keys.hmacShaKeyFor(SecureTokenGenerator.bytes(64)), AUDIENCE, 600, true, Jwts.SIG.HS512);
            String hs512WithRealKey = env.forge(account, Keys.hmacShaKeyFor(env.signingKey.length >= 64 ? env.signingKey : SecureTokenGenerator.bytes(64)),
                    AUDIENCE, 600, true, Jwts.SIG.HS512);
            String noJti = env.forge(account, good, AUDIENCE, 600, false, Jwts.SIG.HS256);
            // O2: 서명 없는 alg:none, JWE 모양(점 5개), 서명은 맞지만 crit 헤더가 있는 토큰도 모두 거부된다.
            var enc = java.util.Base64.getUrlEncoder().withoutPadding();
            String payload = enc.encodeToString(("{\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE + "\",\"sub\":\"" + account
                    + "\",\"jti\":\"" + UUID.randomUUID() + "\",\"exp\":" + (env.clock.instant().getEpochSecond() + 600) + "}").getBytes());
            String algNone = enc.encodeToString("{\"alg\":\"none\"}".getBytes()) + "." + payload + ".";
            String jwe = "a.b.c.d.e";
            String critHeader = enc.encodeToString("{\"alg\":\"HS256\",\"crit\":[\"x\"],\"x\":1}".getBytes());
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(env.signingKey, "HmacSHA256"));
            String crit = critHeader + "." + payload + "." + enc.encodeToString(mac.doFinal((critHeader + "." + payload).getBytes()));
            for (String bad : new String[] {forged, wrongAud, expired, hs512, hs512WithRealKey, noJti, "not-a-jwt", algNone, jwe, crit, null}) {
                assertThat(issue(mvc, bad).getResponse().getStatus()).as(String.valueOf(bad)).isEqualTo(401);
                assertThat(confirm(mvc, bad == null ? "" : bad, "x".repeat(43)).getResponse().getStatus()).isEqualTo(401);
            }
            // 만료는 시계로도 확인한다: 정상 토큰이라도 30분 + 허용 오차를 넘기면 거부된다.
            env.clock.now = env.clock.now.plusSeconds(1800 + 31);
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(401);
        });
    }

    @Test
    void suspendedRevokedOrRevokePendingAccountIsForbiddenEvenWithAValidSignature() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            Map<String, AttributeValue> key = Map.of("accountId", s(account.toString()));
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(200);

            env.db.setAttribute(STATUS, key, "accountStatus", s("SUSPENDED"));
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(403);
            env.db.setAttribute(STATUS, key, "accountStatus", s("ACTIVE"));

            env.db.setAttribute(STATUS, key, "devAiAccess", s("REVOKED"));
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(403);
            env.db.setAttribute(STATUS, key, "devAiAccess", s("GRANTED"));

            env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE")));
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(403);
            env.db.setAttribute(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE")),
                    "resolvedAt", AttributeValue.builder().n("1").build());
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(200);
        });
    }

    @Test
    void consentTokenIsBoundToTheJtiSoARefreshInvalidatesIt() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            var body = JSON.readTree(issue(mvc, token).getResponse().getContentAsString());
            // 같은 계정의 새 로그인은 새 jti를 가진 새 Access JWT를 만든다. 옛 jti에 묶인 동의 토큰은 새 토큰으로 확정할 수 없다.
            LoginSuccess again = (LoginSuccess) services.session().login(loginId, "correct-horse", INTERACTION);
            assertThat(confirm(mvc, again.access().value(), body.get("consentToken").asString()).getResponse().getStatus()).isEqualTo(403);
            RefreshSuccess refreshed = (RefreshSuccess) services.session().refresh(again.refreshToken());
            var fresh = JSON.readTree(issue(mvc, refreshed.access().value()).getResponse().getContentAsString());
            assertThat(confirm(mvc, refreshed.access().value(), fresh.get("consentToken").asString()).getResponse().getStatus()).isEqualTo(200);
        });
    }

    @Test
    void emptyClientListRefusesEveryClientWithInvalidRequest() {
        Env env = new Env();
        env.runner().withPropertyValues("platform.identity.dev-ai.consent-clients[0].client-id=other",
                "platform.identity.dev-ai.consent-clients[0].name=Other",
                "platform.identity.dev-ai.consent-clients[0].scopes-cap=read").run(context -> {
            assertThat(context).hasNotFailed();
            DevAiAuthServices services = DevMailboxes.services(context);
            String loginId = "cons." + UUID.randomUUID().toString().substring(0, 8);
            services.signup().signup(loginId, loginId + "@example.com", "correct-horse");
            services.verification().request(loginId);
            services.verification().confirm(loginId, DevMailboxes.of(services).peek(loginId + "@example.com").orElseThrow());
            env.db.setAttribute(STATUS, Map.of("accountId", s(env.db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER")))
                    .get("accountId").s())), "devAiAccess", s("GRANTED"));
            LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse", INTERACTION);
            // client-42는 이 설정에서 override돼 바뀐 목록(index 0 = other)에 없다.
            assertThat(issue(mvc(context), login.access().value()).getResponse().getStatus()).isEqualTo(400);
        });
    }

    @Test
    void consentRoutesAllowTheExactOriginWithoutCredentials() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            for (String path : new String[] {"/api/v1/auth/dev-ai/consent/token", "/api/v1/auth/dev-ai/consent/confirm"}) {
                var preflight = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options(path)
                        .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "authorization,content-type")).andReturn().getResponse();
                assertThat(preflight.getStatus()).as(path).isEqualTo(200);
                assertThat(preflight.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
                assertThat(preflight.getHeader("Access-Control-Allow-Credentials")).as(path).isNull();
                var other = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options(path)
                        .header("Origin", "https://evil.example.test").header("Access-Control-Request-Method", "POST"))
                        .andReturn().getResponse();
                assertThat(other.getStatus()).as(path).isEqualTo(403);
                assertThat(other.getHeader("Access-Control-Allow-Origin")).isNull();
            }
            // 실제 요청 응답에도 credentials 헤더가 없다.
            var actual = issue(mvc, token).getResponse();
            assertThat(actual.getStatus()).isEqualTo(200);
            assertThat(actual.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
            assertThat(actual.getHeader("Access-Control-Allow-Credentials")).isNull();
        });
    }

    @Test
    void consentRoutesRefuseToStartTogetherWithTheProductAuthComposition() {
        new Env().runner().withPropertyValues("platform.identity.auth.enabled=true").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("cannot be combined with platform.identity.auth.enabled=true");
        });
    }

    // ---- 연결 동의 전 최근 로그인 확인(부록 M.3) --------------------------------------------

    private static MvcResult issueFor(MockMvc mvc, String bearer, String interaction) throws Exception {
        return mvc.perform(post("/api/v1/auth/dev-ai/consent/token").contentType(MediaType.APPLICATION_JSON)
                .header("Origin", ORIGIN).header("Authorization", "Bearer " + bearer)
                .content("{\"clientId\":\"client-42\",\"interactionUid\":\"" + interaction + "\",\"scope\":\"read write\"}")).andReturn();
    }

    private static MvcResult confirmFor(MockMvc mvc, String bearer, String token, String interaction) throws Exception {
        return mvc.perform(post("/api/v1/auth/dev-ai/consent/confirm").contentType(MediaType.APPLICATION_JSON)
                .header("Origin", ORIGIN).header("Authorization", "Bearer " + bearer)
                .content("{\"clientId\":\"client-42\",\"interactionUid\":\"" + interaction + "\",\"bindingHash\":\"" + BINDING
                        + "\",\"consentToken\":\"" + token + "\",\"scope\":\"read write\"}")).andReturn();
    }

    private static String consentToken(MvcResult issued) throws Exception {
        assertThat(issued.getResponse().getStatus()).isEqualTo(200);
        return JSON.readTree(issued.getResponse().getContentAsString()).get("consentToken").asString();
    }

    private static void assertRefused(MvcResult result, String body) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString()).isEqualTo(body);
        assertThat(result.getResponse().getHeader("Cache-Control")).isEqualTo("no-store");
    }

    private static void assertRecentLoginRequired(MvcResult result) throws Exception {
        assertRefused(result, "{\"error\":\"RECENT_LOGIN_REQUIRED\"}");
    }

    private static long consumed(Env env) {
        return env.db.items(IDENTITY).stream()
                .filter(i -> i.get("pk").s().startsWith("CONSENT#") && i.containsKey("consumedAt")).count();
    }

    @Test
    void theLoginWindowEndsAtSixHundredSecondsOnBothRoutes() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            Instant login = env.clock.now;
            env.clock.now = login.plusSeconds(600);
            String atEdge = consentToken(issue(mvc, token));
            String kept = consentToken(issue(mvc, token));
            assertThat(confirm(mvc, token, atEdge).getResponse().getStatus()).isEqualTo(200);

            env.clock.now = login.plusSeconds(601);
            assertRecentLoginRequired(issue(mvc, token));
            // 동의 토큰의 수명(300초)이 남아 있어도 확정하지 않는다. 토큰은 소비되지 않고 핸드오프도 늘지 않는다.
            assertRecentLoginRequired(confirm(mvc, token, kept));
            assertThat(consumed(env)).isEqualTo(1);
            assertThat(env.db.items(HANDOFF)).hasSize(1);
        });
    }

    @Test
    void refreshKeepsTheOriginalLoginAndDoesNotReopenTheWindow() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse", INTERACTION);
            long loginAt = env.clock.now.getEpochSecond();
            env.clock.now = env.clock.now.plusSeconds(300);
            RefreshSuccess first = (RefreshSuccess) services.session().refresh(login.refreshToken());
            var claims = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(env.signingKey)).clock(() -> Date.from(env.clock.now)).build()
                    .parseSignedClaims(first.access().value()).getPayload();
            assertThat(claims.get("login_at", Long.class)).isEqualTo(loginAt);
            assertThat(claims.get("login_interaction", String.class)).isEqualTo(INTERACTION);
            // 화면 새로고침: 갱신한 Access로도 같은 연결 요청의 동의를 이어 갈 수 있다.
            assertThat(issue(mvc, first.access().value()).getResponse().getStatus()).isEqualTo(200);

            env.clock.now = env.clock.now.plusSeconds(301);
            RefreshSuccess second = (RefreshSuccess) services.session().refresh(first.refreshToken());
            assertRecentLoginRequired(issue(mvc, second.access().value()));
        });
    }

    /** 이 변경 전에 연 세션: 갱신은 되지만 증거가 없어 연결 동의에는 다시 로그인이 필요하다. */
    @Test
    void aSessionOpenedBeforeLoginEvidenceExistedStillRefreshesButNeedsANewLoginToConsent() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse", INTERACTION);
            for (var item : env.db.items(IDENTITY)) {
                if (item.get("sk").s().startsWith("RFAM#")) {
                    var old = new java.util.HashMap<>(item);
                    old.remove("authenticatedAt");
                    old.remove("loginInteractionUid");
                    env.db.putRaw(IDENTITY, old);
                }
            }
            RefreshSuccess refreshed = (RefreshSuccess) services.session().refresh(login.refreshToken());
            assertRecentLoginRequired(issue(mvc, refreshed.access().value()));
        });
    }

    @Test
    void reloadingAndRetryingTheSameConnectionRequestIsNotBlocked() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            for (int reload = 0; reload < 3; reload++) {
                consentToken(issue(mvc, token));
                env.clock.now = env.clock.now.plusSeconds(5);
            }
            String last = consentToken(issue(mvc, token));
            assertThat(confirm(mvc, token, last).getResponse().getStatus()).isEqualTo(200);
            // 확정 응답을 잃은 뒤 같은 화면에서 새 동의 토큰으로 다시 시도한다.
            assertThat(confirm(mvc, token, consentToken(issue(mvc, token))).getResponse().getStatus()).isEqualTo(200);
        });
    }

    @Test
    void aLoginWithoutAConnectionRequestCannotConsentEvenWhenTheEntryValuesAreSentLater() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            // 완료 주소를 진입값과 함께 직접 열어도 서버가 받는 것은 이 요청이고, 로그인 기록은 바뀌지 않는다.
            LoginSuccess web = (LoginSuccess) services.session().login(loginId, "correct-horse");
            assertRecentLoginRequired(issue(mvc, web.access().value()));
            assertRecentLoginRequired(confirm(mvc, web.access().value(), "x".repeat(43)));
            RefreshSuccess refreshed = (RefreshSuccess) services.session().refresh(web.refreshToken());
            assertRecentLoginRequired(issue(mvc, refreshed.access().value()));
            assertThat(env.db.items(IDENTITY)).noneMatch(i -> i.get("pk").s().startsWith("CONSENT#"));
        });
    }

    @Test
    void eachLoginOnlyServesItsOwnConnectionRequestAcrossTabsAndAccounts() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            String other = "other." + UUID.randomUUID().toString().substring(0, 8);
            services.signup().signup(other, other + "@example.com", "correct-horse");
            services.verification().request(other);
            services.verification().confirm(other, DevMailboxes.of(services).peek(other + "@example.com").orElseThrow());
            String a = ((LoginSuccess) services.session().login(loginId, "correct-horse", "uid-A")).access().value();
            env.clock.now = env.clock.now.plusSeconds(1);
            String b = ((LoginSuccess) services.session().login(loginId, "correct-horse", "uid-B")).access().value();
            String c = ((LoginSuccess) services.session().login(other, "correct-horse", "uid-C")).access().value();

            assertRecentLoginRequired(issueFor(mvc, a, "uid-B"));
            assertRecentLoginRequired(issueFor(mvc, b, "uid-A"));
            assertRecentLoginRequired(issueFor(mvc, c, "uid-A"));
            assertRecentLoginRequired(issueFor(mvc, a, "uid-C"));

            String tokenA = consentToken(issueFor(mvc, a, "uid-A"));
            // 발급 뒤 다른 연결 요청으로 확정하면 거부하고 토큰은 그대로 둔다.
            assertRecentLoginRequired(confirmFor(mvc, a, tokenA, "uid-B"));
            assertRecentLoginRequired(confirmFor(mvc, c, tokenA, "uid-A"));
            assertThat(consumed(env)).isZero();
            assertThat(env.db.items(HANDOFF)).isEmpty();
            assertThat(confirmFor(mvc, a, tokenA, "uid-A").getResponse().getStatus()).isEqualTo(200);
            assertThat(confirmFor(mvc, b, consentToken(issueFor(mvc, b, "uid-B")), "uid-B").getResponse().getStatus()).isEqualTo(200);
            assertThat(confirmFor(mvc, c, consentToken(issueFor(mvc, c, "uid-C")), "uid-C").getResponse().getStatus()).isEqualTo(200);
        });
    }

    private static String access(Env env, UUID account, Object loginAt, Object interaction) {
        Instant now = env.clock.instant();
        return Jwts.builder().issuer(ISSUER).audience().single(AUDIENCE).subject(account.toString())
                .id(UUID.randomUUID().toString()).issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(600)))
                .claim("login_at", loginAt).claim("login_interaction", interaction)
                .signWith(Keys.hmacShaKeyFor(env.signingKey), Jwts.SIG.HS256).compact();
    }

    @Test
    void missingMalformedOrOutOfWindowEvidenceIsRefusedOnBothRoutes() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long now = env.clock.now.getEpochSecond();
            for (String ok : new String[] {access(env, account, now + 10, INTERACTION), access(env, account, now - 600, INTERACTION)}) {
                assertThat(confirm(mvc, ok, consentToken(issue(mvc, ok))).getResponse().getStatus()).isEqualTo(200);
            }
            for (String bad : new String[] {
                    access(env, account, null, null), access(env, account, now, null),
                    access(env, account, now + 11, INTERACTION), access(env, account, now - 601, INTERACTION),
                    access(env, account, Long.MIN_VALUE, INTERACTION), access(env, account, Long.MAX_VALUE, INTERACTION),
                    access(env, account, now, 7), access(env, account, now, "")}) {
                assertRecentLoginRequired(issue(mvc, bad));
                assertRecentLoginRequired(confirm(mvc, bad, "x".repeat(43)));
            }
            // 이 연결 요청에서 로그인했지만 인증 시각이 없거나 정수가 아니다.
            for (String unverified : new String[] {access(env, account, null, INTERACTION),
                    access(env, account, Long.toString(now), INTERACTION), access(env, account, now + 0.5, INTERACTION)}) {
                assertRecentLoginRequired(issue(mvc, unverified));
                assertRecentLoginRequired(confirm(mvc, unverified, "x".repeat(43)));
            }
        });
    }

    /** Google 로그인 한 번. auth_time은 id_token의 원래 JSON 값 그대로 token endpoint 응답에 싣는다(null이면 없음). */
    private static String googleLogin(Env env, DevAiAuthServices services, String sub, String interaction, String authTimeJson) throws Exception {
        long now = env.clock.now.getEpochSecond();
        String[] nonce = new String[1];
        var http = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        @SuppressWarnings("unchecked")
        java.net.http.HttpResponse<String> response = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        org.mockito.Mockito.when(response.statusCode()).thenReturn(200);
        org.mockito.Mockito.when(response.body()).thenAnswer(call -> {
            String payload = "{\"iss\":\"https://accounts.google.com\",\"aud\":\"google-client\",\"sub\":\"" + sub
                    + "\",\"email\":\"" + sub + "@gmail.com\",\"email_verified\":true,\"nonce\":\"" + nonce[0] + "\",\"iat\":" + now
                    + ",\"exp\":" + (now + 600) + (authTimeJson == null ? "" : ",\"auth_time\":" + authTimeJson) + "}";
            var b64 = java.util.Base64.getUrlEncoder().withoutPadding();
            return "{\"id_token\":\"" + b64.encodeToString("{}".getBytes()) + "." + b64.encodeToString(payload.getBytes()) + ".sig\"}";
        });
        org.mockito.Mockito.doReturn(response).when(http).send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var google = new com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService(
                new DynamoOAuthStateAdapter(env.db, IDENTITY),
                new com.ranikunlabs.platform.identity.adapter.devai.GoogleTokenClient("google-client", () -> "test-value",
                        java.net.URI.create("https://token.example.test"), http),
                new DynamoGoogleAccountAdapter(env.db, IDENTITY, STATUS, env.clock, email -> "k1#" + email.hashCode(), 0),
                services.session(), env.clock, "google-client", "https://api.example.test/callback", 10);
        var started = google.start(interaction == null ? null
                : new com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry(
                        "client-42", interaction, BINDING, "read write"));
        nonce[0] = DevAiGoogleLoginFlowTest.param(started.authorizationUrl(), "nonce");
        var done = google.complete("code", DevAiGoogleLoginFlowTest.param(started.authorizationUrl(), "state"), null, started.bindingCookie());
        // 로그인 결과: auth_time과 무관하게 성공이다.
        assertThat(done).as("auth_time=" + authTimeJson)
                .isInstanceOf(com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded.class);
        String refresh = ((com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded) done).refreshToken();
        return ((RefreshSuccess) services.session().refresh(refresh)).access().value();
    }

    @Test
    void googleLoginWithAVerifiedRecentAuthTimeAllowsConsent() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long now = env.clock.now.getEpochSecond();
            // 동의 결과: 콜백 시각의 최근 인증 창 안인 auth_time만 허용한다. 신규 가입 직후와 기존 계정 로그인이 같다.
            for (long recent : new long[] {now, now - 600, now + 10}) {
                String sub = "ok" + (recent - now + 1000);
                for (int again = 0; again < 2; again++) {
                    String access = googleLogin(env, services, sub, INTERACTION, Long.toString(recent));
                    assertThat(confirm(mvc, access, consentToken(issue(mvc, access))).getResponse().getStatus()).isEqualTo(200);
                }
            }
        });
    }

    @Test
    void googleLoginWithoutARecentAuthTimeStillWorksButCannotConsent() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long now = env.clock.now.getEpochSecond();
            for (String bad : new String[] {null, Long.toString(now - 601), Long.toString(now - 3600), Long.toString(now + 11), "\"" + now + "\"", now + ".5", "null", "true"}) {
                String access = googleLogin(env, services, "bad", INTERACTION, bad);
                assertRecentLoginRequired(issue(mvc, access));
                assertRecentLoginRequired(confirm(mvc, access, "x".repeat(43)));
                // 다른 연결 요청에는 쓸 수 없다는 것이 먼저다.
                assertRecentLoginRequired(issueFor(mvc, access, "uid-B"));
            }
            // 연결 없이 한 Google 로그인은 auth_time이 있어도 연결 동의에 쓸 수 없다.
            assertRecentLoginRequired(issue(mvc, googleLogin(env, services, "web", null, Long.toString(now))));
        });
    }

    @Test
    void theGoogleWindowCountsFromAuthTimeNotFromTheCallback() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long now = env.clock.now.getEpochSecond();
            String access = googleLogin(env, services, "aged", INTERACTION, Long.toString(now - 10));
            env.clock.now = env.clock.now.plusSeconds(590);
            assertThat(issue(mvc, access).getResponse().getStatus()).isEqualTo(200);
            env.clock.now = env.clock.now.plusSeconds(1);
            assertRecentLoginRequired(issue(mvc, access));
        });
    }

    // ---- 인증 한 번은 연결 요청 하나에만(부록 M.3) -----------------------------------------

    private static long uses(Env env) {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().startsWith("LOGINUSE#")).count();
    }

    private static void assertConfirmed(MvcResult result) {
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void oneAuthenticationServesOneConnectionRequestAndOnlyItsHashIsRecorded() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long at = env.clock.now.getEpochSecond();
            String a = access(env, account, at, "uid-A");
            String b = access(env, account, at, "uid-B");
            String tokenA = consentToken(issueFor(mvc, a, "uid-A"));
            String tokenB = consentToken(issueFor(mvc, b, "uid-B"));
            // A가 동의 없이 떠난 사이 B가 확정하면 그 인증은 B의 것이다.
            assertConfirmed(confirmFor(mvc, b, tokenB, "uid-B"));
            assertRecentLoginRequired(confirmFor(mvc, a, tokenA, "uid-A"));
            assertThat(consumed(env)).as("거부된 확정은 토큰을 소비하지 않는다").isEqualTo(1);
            assertThat(env.db.items(HANDOFF)).hasSize(1);
            // 토큰도 이미 쓰였고 인증도 다른 요청의 것이면 토큰 거부로 답한다.
            assertRefused(confirmFor(mvc, a, tokenB, "uid-A"), "{\"error\":\"CSRF_INVALID\"}");

            var use = env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("LOGINUSE#" + at)));
            assertThat(use).containsOnlyKeys("pk", "sk", "interactionHash", "ttl");
            assertThat(use.get("interactionHash").s()).matches("[0-9a-f]{64}");
            assertThat(use.get("ttl").n()).isEqualTo(Long.toString(at + 600 + 86_400));
        });
    }

    @Test
    void concurrentConfirmationsOfOneAuthenticationLetOneConnectionRequestThrough() {
        for (int round = 0; round < 10; round++) {
            Env env = new Env();
            env.with((services, mvc, account, token, loginId) -> {
                long at = env.clock.now.getEpochSecond();
                String a = access(env, account, at, "uid-A");
                String b = access(env, account, at, "uid-B");
                String tokenA = consentToken(issueFor(mvc, a, "uid-A"));
                String tokenB = consentToken(issueFor(mvc, b, "uid-B"));
                var start = new java.util.concurrent.CountDownLatch(1);
                try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                    var first = pool.submit(() -> {
                        start.await();
                        return confirmFor(mvc, a, tokenA, "uid-A");
                    });
                    var second = pool.submit(() -> {
                        start.await();
                        return confirmFor(mvc, b, tokenB, "uid-B");
                    });
                    start.countDown();
                    boolean aWon = first.get().getResponse().getStatus() == 200;
                    assertConfirmed(aWon ? first.get() : second.get());
                    assertRecentLoginRequired(aWon ? second.get() : first.get());
                }
                assertThat(consumed(env)).isEqualTo(1);
                assertThat(uses(env)).isEqualTo(1);
                assertThat(env.db.items(HANDOFF)).hasSize(1);
            });
        }
    }

    @Test
    void theSameConnectionRequestCanRetryAfterALostResponseOrAFailedHandoff() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            assertConfirmed(confirm(mvc, token, consentToken(issue(mvc, token))));
            // 응답을 잃은 화면은 새 동의 토큰으로 다시 확정한다.
            env.clock.now = env.clock.now.plusSeconds(20);
            assertConfirmed(confirm(mvc, token, consentToken(issue(mvc, token))));

            String beforeFailure = consentToken(issue(mvc, token));
            env.db.failNextPut(HANDOFF);
            assertThat(confirm(mvc, token, beforeFailure).getResponse().getStatus()).isEqualTo(500);
            assertConfirmed(confirm(mvc, token, consentToken(issue(mvc, token))));
            assertThat(uses(env)).isEqualTo(1);
            assertThat(env.db.items(HANDOFF)).hasSize(3);
        });
    }

    @Test
    void differentAuthenticationsOfOneAccountAreIndependentOfConfirmationOrder() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            long now = env.clock.now.getEpochSecond();
            String later = access(env, account, now, "uid-A");
            String earlier = access(env, account, now - 90, "uid-B");
            assertConfirmed(confirmFor(mvc, later, consentToken(issueFor(mvc, later, "uid-A")), "uid-A"));
            assertConfirmed(confirmFor(mvc, earlier, consentToken(issueFor(mvc, earlier, "uid-B")), "uid-B"));
            assertThat(uses(env)).isEqualTo(2);
        });
    }

    /** Google이 두 연결 요청에 같은 auth_time을 돌려줘도 한 요청만 확정한다. 로그인은 둘 다 된다. */
    @Test
    void theSameGoogleAuthTimeConfirmsOnlyOneConnectionRequest() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            String at = Long.toString(env.clock.now.getEpochSecond());
            String a = googleLogin(env, services, "again", "uid-A", at);
            assertConfirmed(confirmFor(mvc, a, consentToken(issueFor(mvc, a, "uid-A")), "uid-A"));
            env.clock.now = env.clock.now.plusSeconds(60);
            String b = googleLogin(env, services, "again", "uid-B", at);
            assertRecentLoginRequired(confirmFor(mvc, b, consentToken(issueFor(mvc, b, "uid-B")), "uid-B"));
            assertThat(env.db.items(HANDOFF)).hasSize(1);
        });
    }

    @Test
    void aTransactionConflictIsRetriedBrieflyAndThenAnsweredAsUnavailableWithoutConsuming() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            String consent = consentToken(issue(mvc, token));
            int before = env.db.transactCalls();
            conflicts(env, 3);
            assertThat(confirm(mvc, token, consent).getResponse().getStatus()).isEqualTo(503);
            assertThat(env.db.transactCalls() - before).isEqualTo(3);
            assertThat(consumed(env)).isZero();
            assertThat(uses(env)).isZero();
            assertThat(env.db.items(HANDOFF)).isEmpty();
            // 충돌이 그치면 같은 토큰이 그대로 쓰인다.
            conflicts(env, 2);
            assertConfirmed(confirm(mvc, token, consent));

            // 조건 실패는 충돌과 달리 다시 보내지 않는다.
            String other = access(env, account, env.clock.now.getEpochSecond(), "uid-B");
            String refused = consentToken(issueFor(mvc, other, "uid-B"));
            before = env.db.transactCalls();
            assertRecentLoginRequired(confirmFor(mvc, other, refused, "uid-B"));
            assertThat(env.db.transactCalls() - before).isEqualTo(1);
            // 충돌과 조건 실패가 섞이면 조건 실패의 응답이 이긴다.
            before = env.db.transactCalls();
            cancelled(env, "TransactionConflict", "ConditionalCheckFailed");
            assertRecentLoginRequired(confirmFor(mvc, other, refused, "uid-B"));
            cancelled(env, "ConditionalCheckFailed", "ConditionalCheckFailed");
            assertRefused(confirmFor(mvc, other, refused, "uid-B"), "{\"error\":\"CSRF_INVALID\"}");
            assertThat(env.db.transactCalls() - before).isEqualTo(2);
        });
    }

    private static void conflicts(Env env, int count) {
        for (int i = 0; i < count; i++) {
            cancelled(env, "TransactionConflict", "None");
        }
    }

    private static void cancelled(Env env, String... codes) {
        env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT,
                (RuntimeException) software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException.builder().message("cancelled")
                        .cancellationReasons(java.util.Arrays.stream(codes).map(code -> software.amazon.awssdk.services.dynamodb.model
                                .CancellationReason.builder().code(code).build()).toList()).build(), null));
    }
}
