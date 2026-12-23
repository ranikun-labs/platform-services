package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiConsentTokenStoreConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiConsentHttpConfiguration;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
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
                            "platform.identity.dev-ai-auth.terms=1.0|2020-01-01|reagree",
                            "platform.identity.dev-ai-auth.privacy-notice-version=1.0",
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
                services.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED);
                services.verification().request(loginId);
                assertThat(services.verification().confirm(loginId, DevMailboxes.of(services).peek(email).orElseThrow()))
                        .isEqualTo(ConfirmOutcome.CONFIRMED);
                LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse");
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

    /**
     * 운영자 명령으로 정지하거나 탈퇴 처리한 계정(부록 N-T1의 Core 쪽): 로그인, refresh, 새 연결의 동의 토큰 발급과 확정이 모두 거부된다.
     * MCP 호출은 연결 서버가 같은 상태 행으로 판정하므로, 여기서는 그 판정이 읽는 값(상태, 자격, mcpRevokedAfter)을 확인한다.
     */
    @Test
    void operatorSuspendAndWithdrawCloseLoginRefreshAndNewConnections() {
        Env env = new Env();
        env.with((services, mvc, account, token, loginId) -> {
            var operator = new AccountStatusCommandService(
                    new DynamoAccountStatusStoreAdapter(env.db, STATUS, IDENTITY, env.clock), env.clock, 30);
            String arn = "arn:aws:sts::123456789012:assumed-role/ops/session-1";
            Map<String, AttributeValue> key = Map.of("accountId", s(account.toString()));
            String refresh = ((LoginSuccess) services.session().login(loginId, "correct-horse")).refreshToken();
            String consent = JSON.readTree(issue(mvc, token).getResponse().getContentAsString()).get("consentToken").asString();

            assertThat(operator.changeStatusByOperator(account, OperatorStatusCommand.SUSPEND, arn, "사유", null))
                    .isEqualTo(OperatorStatusResult.CHANGED);
            assertClosed(services, mvc, loginId, refresh, token, consent);
            assertThat(env.db.item(STATUS, key).get("accountStatus").s()).isEqualTo("SUSPENDED");
            assertThat(Long.parseLong(env.db.item(STATUS, key).get("mcpRevokedAfter").n()))
                    .isGreaterThanOrEqualTo(env.clock.now.getEpochSecond());

            // 정지를 풀면 다시 로그인할 수 있다. 정지 전 로그인은 되살아나지 않는다.
            assertThat(operator.changeStatusByOperator(account, OperatorStatusCommand.UNSUSPEND, arn, "사유", null))
                    .isEqualTo(OperatorStatusResult.CHANGED);
            env.clock.now = env.clock.now.plusSeconds(31);
            assertThat(services.session().refresh(refresh)).isNotInstanceOf(RefreshSuccess.class);
            assertThat(issue(mvc, token).getResponse().getStatus()).isEqualTo(401);
            assertThat(confirm(mvc, token, consent).getResponse().getStatus()).isEqualTo(401);
            LoginSuccess again = (LoginSuccess) services.session().login(loginId, "correct-horse");
            String freshConsent = JSON.readTree(issue(mvc, again.access().value()).getResponse().getContentAsString())
                    .get("consentToken").asString();

            long version = Long.parseLong(env.db.item(STATUS, key).get("version").n());
            assertThat(operator.changeStatusByOperator(account, OperatorStatusCommand.WITHDRAW, arn, "사유", version))
                    .isEqualTo(OperatorStatusResult.CHANGED);
            assertClosed(services, mvc, loginId, again.refreshToken(), again.access().value(), freshConsent);
            assertThat(operator.changeStatusByOperator(account, OperatorStatusCommand.UNSUSPEND, arn, "사유", null))
                    .isEqualTo(OperatorStatusResult.NOT_ALLOWED);
            var row = env.db.item(STATUS, key);
            assertThat(row.get("accountStatus").s()).isEqualTo("WITHDRAWN");
            assertThat(row.get("devAiAccess").s()).isEqualTo("REVOKED");
            assertThat(row.get("withdrawnAt").n()).isEqualTo(Long.toString(env.clock.now.getEpochSecond()));
            assertThat(env.db.items(HANDOFF)).isEmpty();
        });
    }

    private static void assertClosed(DevAiAuthServices services, MockMvc mvc, String loginId, String refresh, String bearer,
                                     String consent) throws Exception {
        assertThat(services.session().login(loginId, "correct-horse")).isNotInstanceOf(LoginSuccess.class);
        assertThat(services.session().refresh(refresh)).isNotInstanceOf(RefreshSuccess.class);
        assertThat(issue(mvc, bearer).getResponse().getStatus()).isEqualTo(403);
        assertThat(confirm(mvc, bearer, consent).getResponse().getStatus()).isEqualTo(403);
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
            LoginSuccess again = (LoginSuccess) services.session().login(loginId, "correct-horse");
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
            services.signup().signup(loginId, loginId + "@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request(loginId);
            services.verification().confirm(loginId, DevMailboxes.of(services).peek(loginId + "@example.com").orElseThrow());
            env.db.setAttribute(STATUS, Map.of("accountId", s(env.db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER")))
                    .get("accountId").s())), "devAiAccess", s("GRANTED"));
            LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse");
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
}
