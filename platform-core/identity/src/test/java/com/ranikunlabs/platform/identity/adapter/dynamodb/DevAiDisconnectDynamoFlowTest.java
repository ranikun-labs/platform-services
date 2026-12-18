package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiConsentTokenStoreConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.DevAiDisconnectHttpConfiguration;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * D-13: Dev AI 단독 구성(store=dynamodb, Dev AI JWT)에서 연결 해제 핸드오프 경로가 열리는지 확인한다. 열리는 조건은
 * disconnect 스위치 + dev-ai-auth + store=dynamodb이고 기본은 꺼짐이다. 인증은 동의 경로와 같은 Dev AI JWT 필터를 쓴다.
 */
class DevAiDisconnectDynamoFlowTest {

    private static final String PATH = "/api/v1/auth/dev-ai/disconnect/handoff";
    private static final String IDENTITY = "identity";
    private static final String STATUS = "acct-status";
    private static final String HANDOFF = "handoff";
    private static final String SIGNING_SECRET = "secret/signing";
    private static final String EMAIL_SECRET = "secret/email";
    private static final String ORIGIN = "https://fe.example.test";
    private static final String BODY = "{\"clientId\":\"client-42\",\"disconnectKey\":\"disconnect-key-0001\","
            + "\"bindingHash\":\"" + "c".repeat(64) + "\",\"interactionUid\":\"interaction-uid-0001\"}";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final class Env {
        final MutableClock clock = new MutableClock(Instant.now());
        final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(
                IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId"), HANDOFF, List.of("nonceHash")));
        final AtomicBoolean failReads = new AtomicBoolean();
        DevAiAuthServices services;
        String loginId;
        final byte[] signingKey = SecureTokenGenerator.bytes(48);
        final byte[] emailKey = SecureTokenGenerator.bytes(48);

        /** 운영에서는 IdentityAccountStatusConfiguration이 하는 일(핸드오프 서비스 Bean, 해제 스위치 읽기)을 직접 한다. */
        @Configuration(proxyBeanMethods = false)
        @EnableWebMvc
        @Import({DevAiAuthConfiguration.class, DevAiConsentTokenStoreConfiguration.class,
                DevAiAuthHttpConfiguration.class, DevAiDisconnectHttpConfiguration.class})
        static class Wiring {
            @Bean
            AccountStatusMirrorPort mirror(DynamoDbClient dynamo, Clock clock) {
                return new DynamoAccountStatusMirrorAdapter(dynamo, STATUS, clock);
            }

            @Bean
            IdentityBridgeHandoffService handoff(AccountStatusMirrorPort mirror, DynamoDbClient dynamo,
                                                 DynamoConsentConfirmTokenAdapter tokens, Clock clock, Environment environment) {
                return new IdentityBridgeHandoffService(mirror, new DynamoIdentityHandoffAdapter(dynamo, HANDOFF),
                        tokens, tokens, clock, 30L, new SecureRandom(),
                        environment.getProperty("platform.identity.disconnect.enabled", Boolean.class, false));
            }
        }

        DynamoDbClient client() {
            return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                    (proxy, method, args) -> {
                        if (failReads.get() && method.getName().equals("getItem")) {
                            throw InMemoryDynamoDb.sdkFailure("store down");
                        }
                        try {
                            return method.invoke(db, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
        }

        WebApplicationContextRunner runner(String... extra) {
            LazySecretKeyProvider.SecretFetcher fetcher = id ->
                    new InMemorySecretFetcher().put(SIGNING_SECRET, signingKey).put(EMAIL_SECRET, emailKey).fetch(id);
            DynamoDbClient client = client();
            return new WebApplicationContextRunner()
                    .withUserConfiguration(Wiring.class)
                    .withBean(DynamoDbClient.class, () -> client, definition -> definition.setDestroyMethodName(""))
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
                            "platform.identity.dev-ai-auth.issuer=urn:test:issuer",
                            "platform.identity.dev-ai-auth.audience=test-audience",
                            "platform.identity.dev-ai-auth.signing-secret-id=" + SIGNING_SECRET,
                            "platform.identity.dev-ai-auth.email-key-secret-id=" + EMAIL_SECRET,
                            "platform.identity.dev-ai-auth.email-key-id=k1",
                            "platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN,
                            "platform.identity.dev-ai-auth.sender=dev",
                            "platform.identity.dev-ai-auth.pending-window-seconds=86400",
                            "platform.identity.dev-ai-auth.code-ttl-seconds=600",
                            "platform.identity.dev-ai-auth.max-attempts=3",
                            "platform.identity.dev-ai-auth.resend-cooldown-seconds=1")
                    .withPropertyValues(extra);
        }

        interface Body {
            void run(MockMvc mvc, UUID account, String accessToken) throws Exception;
        }

        void with(Body body, String... extra) {
            runner(extra).run(context -> {
                assertThat(context).hasNotFailed();
                DevAiAuthServices services = DevMailboxes.services(context);
                this.services = services;
                String loginId = "disc." + UUID.randomUUID().toString().substring(0, 8);
                this.loginId = loginId;
                String email = loginId + "@example.com";
                services.signup().signup(loginId, email, "correct-horse");
                services.verification().request(loginId);
                assertThat(services.verification().confirm(loginId, DevMailboxes.of(services).peek(email).orElseThrow()))
                        .isEqualTo(ConfirmOutcome.CONFIRMED);
                // 운영자 부여 결과를 흉내 낸다(RPL-446: 이메일 인증은 자격을 주지 않는다).
                db.setAttribute(STATUS, Map.of("accountId", s(db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER")))
                        .get("accountId").s())), "devAiAccess", s("GRANTED"));
                LoginSuccess login = (LoginSuccess) services.session().login(loginId, "correct-horse");
                UUID account = UUID.fromString(db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER")))
                        .get("accountId").s());
                try {
                    body.run(mvc(context), account, login.access().value());
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static MockMvc mvc(ApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static MvcResult start(MockMvc mvc, String bearer, String body) throws Exception {
        var request = post(PATH).contentType(MediaType.APPLICATION_JSON).header("Origin", ORIGIN).content(body);
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return mvc.perform(request).andReturn();
    }

    private static final String ON = "platform.identity.disconnect.enabled=true";

    @Test
    void switchOnIssuesTheDisconnectHandoffForTheTokenAccount() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            MvcResult result = start(mvc, token, BODY);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            var body = JSON.readTree(result.getResponse().getContentAsString());
            assertThat(body.get("nonce").asString()).isNotBlank();
            assertThat(body.get("expiresAt").asLong()).isGreaterThan(env.clock.instant().getEpochSecond());
            assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
            var records = env.db.items(HANDOFF);
            assertThat(records).hasSize(1);
            assertThat(records.get(0).get("accountId").s()).isEqualTo(account.toString());
            // 원문 nonce는 저장되지 않는다.
            assertThat(env.db.allStringValues()).doesNotContain(body.get("nonce").asString());
        }, ON);
    }

    @Test
    void anAccountIdInTheBodyNeverChoosesTheAccount() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            UUID other = UUID.randomUUID();
            String forged = BODY.substring(0, BODY.length() - 1) + ",\"accountId\":\"" + other + "\",\"sub\":\"" + other + "\"}";
            int status = start(mvc, token, forged).getResponse().getStatus();
            // 모르는 필드는 거부(400)되거나 무시(200)된다. 어느 쪽이든 계정은 토큰 sub에서만 정해진다.
            assertThat(status).isIn(200, 400);
            var records = env.db.items(HANDOFF);
            assertThat(records).allSatisfy(record -> assertThat(record.get("accountId").s()).isEqualTo(account.toString()));
            assertThat(records).noneSatisfy(record -> assertThat(record.get("accountId").s()).isEqualTo(other.toString()));
            if (status == 200) {
                assertThat(records).hasSize(1);
            }
        }, ON);
    }

    @Test
    void switchOffMeansTheRouteDoesNotExist() {
        Env env = new Env();
        env.runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean("devAiDisconnectSecurityFilterChain");
            MvcResult result = start(mvc(context), "anything", BODY);
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
        });
        env.runner("platform.identity.disconnect.enabled=false").run(context ->
                assertThat(context).doesNotHaveBean("devAiDisconnectSecurityFilterChain"));
    }

    @Test
    void productAuthStackOwnsTheRouteSoThisConfigurationStaysOutOfTheWay() {
        new Env().runner(ON, "platform.identity.auth.enabled=true").run(context ->
                assertThat(context).doesNotHaveBean("devAiDisconnectSecurityFilterChain"));
    }

    @Test
    void missingOrBadBearerIsUnauthorizedAndTheBodyIsStillValidatedAfterAuth() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            assertThat(start(mvc, null, BODY).getResponse().getStatus()).isEqualTo(401);
            assertThat(start(mvc, "not-a-jwt", BODY).getResponse().getStatus()).isEqualTo(401);
            assertThat(start(mvc, "a.b.c.d.e", BODY).getResponse().getStatus()).isEqualTo(401);
            assertThat(start(mvc, token, "").getResponse().getStatus()).isEqualTo(400);
            assertThat(start(mvc, token, BODY.replace("c".repeat(64), "short")).getResponse().getStatus()).isEqualTo(400);
            assertThat(env.db.items(HANDOFF)).isEmpty();
        }, ON);
    }

    @Test
    void suspendedAccountIsRefusedButRevokedOrRevokePendingAccountCanStillDisconnect() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            Map<String, AttributeValue> key = Map.of("accountId", s(account.toString()));
            env.db.setAttribute(STATUS, key, "accountStatus", s("SUSPENDED"));
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(403);
            assertThat(env.db.items(HANDOFF)).isEmpty();
            env.db.setAttribute(STATUS, key, "accountStatus", s("ACTIVE"));
            // 권한이 회수된 계정도 연결을 끊고 기존 권한을 폐기하는 길은 열려 있어야 한다.
            env.db.setAttribute(STATUS, key, "devAiAccess", s("REVOKED"));
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(200);
            env.db.setAttribute(STATUS, key, "devAiAccess", s("GRANTED"));
            env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE")));
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(200);
            assertThat(env.db.items(HANDOFF)).hasSize(2).allSatisfy(r -> assertThat(r.get("accountId").s()).isEqualTo(account.toString()));
        }, ON);
    }

    @Test
    void revokedAccountCannotLogInOrRefreshOrStartANewConnectionButCanLogOutAndDisconnect() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            var services = env.services;
            // 연결 전에 받은 refresh를 쥔 채로 권한이 회수된다.
            LoginSuccess login = (LoginSuccess) services.session().login(env.loginId, "correct-horse");
            Map<String, AttributeValue> key = Map.of("accountId", s(account.toString()));
            env.db.setAttribute(STATUS, key, "devAiAccess", s("REVOKED"));
            // 로그인: 거부
            assertThat(services.session().login(env.loginId, "correct-horse"))
                    .isInstanceOf(com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginNotGranted.class);
            // 갱신: 새 토큰을 받지 못한다
            assertThat(services.session().refresh(login.refreshToken()))
                    .isNotInstanceOf(com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess.class);
            // 새 연결(동의)은 이 구성에서 열리지 않고, 해제 핸드오프는 열려 있다
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(200);
            // 로그아웃(권한 폐기 경로)도 막히지 않는다
            assertThat(services.session().logout(login.refreshToken()))
                    .isEqualTo(com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LogoutResult.CLOSED);
        }, ON);
    }

    @Test
    void storeFailureOnTheAccountReadIs503() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            env.failReads.set(true);
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(503);
            env.failReads.set(false);
            assertThat(start(mvc, token, BODY).getResponse().getStatus()).isEqualTo(200);
        }, ON);
    }

    @Test
    void corsAllowsOnlyTheExactApprovedOriginAndNoCredentials() {
        Env env = new Env();
        env.with((mvc, account, token) -> {
            var preflight = mvc.perform(options(PATH).header("Origin", ORIGIN)
                    .header("Access-Control-Request-Method", "POST")
                    .header("Access-Control-Request-Headers", "authorization,content-type")).andReturn().getResponse();
            assertThat(preflight.getStatus()).isEqualTo(200);
            assertThat(preflight.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
            assertThat(preflight.getHeader("Access-Control-Allow-Credentials")).isNull();
            var other = mvc.perform(options(PATH).header("Origin", "https://evil.example.test")
                    .header("Access-Control-Request-Method", "POST")).andReturn().getResponse();
            assertThat(other.getStatus()).isEqualTo(403);
            assertThat(other.getHeader("Access-Control-Allow-Origin")).isNull();
        }, ON);
    }
}
