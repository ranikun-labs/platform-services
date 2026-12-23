package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthAuthorizationService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthLoginService;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The consent confirm endpoint when the feature is ON (contract §10.2 G2, G4). */
@SpringJUnitWebConfig(DevAiConsentConfirmControllerTest.TestConfiguration.class)
@TestPropertySource(properties = {
        "platform.identity.dev-ai.consent-confirm.enabled=true",
        "platform.identity.dev-ai.fe-origin=https://devai.example",
        "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
        "platform.identity.dev-ai.consent-clients[0].name=Test App",
        "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write"
})
class DevAiConsentConfirmControllerTest {

    private static final String TOKEN = "dummy-access-token";
    private static final String ORIGIN = "https://devai.example";
    private static final String BINDING = "c".repeat(64);
    private static final String CONSENT_TOKEN = "k".repeat(43);
    private static final long NOW = 1_800_000_000L;
    private static final String BODY = "{\"clientId\":\"client-42\",\"interactionUid\":\"interaction-uid-0001\","
            + "\"bindingHash\":\"" + BINDING + "\",\"consentToken\":\"" + CONSENT_TOKEN + "\",\"scope\":\"read write\"}";

    @Autowired WebApplicationContext context;
    @Autowired TokenProviderPort tokenProvider;
    @Autowired AccountStatusMirrorPort mirror;
    @Autowired IdentityHandoffStorePort store;
    @Autowired ConsentConfirmTokenPort tokens;
    MockMvc mvc;
    final UUID account = UUID.randomUUID();

    /** 시계 검사 시험이 요청 처리 중에 벽시계를 옮길 때만 쓴다. */
    private static final java.util.concurrent.atomic.AtomicLong WALL_SECONDS = new java.util.concurrent.atomic.AtomicLong(NOW);

    @BeforeEach
    void setUp() {
        WALL_SECONDS.set(NOW);
        reset(tokenProvider, mirror, store, tokens);
        when(tokenProvider.validateAccessToken(TOKEN)).thenReturn(true);
        when(tokenProvider.getAccountIdFromToken(TOKEN)).thenReturn(account);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(store.putIfAbsent(any())).thenReturn(true);
        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.CONSUMED);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(new DelegatingFilterProxy("springSecurityFilterChain", context),
                        RecentLoginTestFilter.with(1_800_000_000L, "interaction-uid-0001")).build();
    }

    private MockHttpServletRequestBuilder confirm(String body) {
        return post(DevAiConsentConfirmController.PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder authenticated(String body) {
        return confirm(body).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, ORIGIN);
    }

    @Test
    void bearerIsRequiredAndNothingIsWrittenWithoutIt() throws Exception {
        mvc.perform(confirm(BODY).header(HttpHeaders.ORIGIN, ORIGIN)).andExpect(status().isUnauthorized());
        mvc.perform(confirm(BODY).header("Authorization", "Bearer not-the-token").header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(tokens, store);
    }

    @Test
    void validConfirmStoresALoginBridgeRecordWithServerConsentTimeAndReturnsNonceOnce() throws Exception {
        mvc.perform(authenticated(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nonce").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNumber())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        ArgumentCaptor<HandoffRecord> captor = ArgumentCaptor.forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();
        assertThat(record.purpose()).isEqualTo("login_bridge");
        assertThat(record.accountId()).isEqualTo(account);
        assertThat(record.clientId()).isEqualTo("client-42");
        assertThat(record.bindingHash()).isEqualTo(BINDING);
        assertThat(record.interactionUid()).isEqualTo("interaction-uid-0001");
        assertThat(record.scope()).isEqualTo("read write");
        assertThat(record.consentedAt()).isEqualTo(record.createdAt());
        assertThat(record.createdAt()).isEqualTo(clockNow());
    }

    @Test
    void wrongOrMissingOriginIsCsrfRefusedAndNothingIsConsumedOrWritten() throws Exception {
        mvc.perform(confirm(BODY).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF_INVALID"));
        mvc.perform(confirm(BODY).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF_INVALID"));
        mvc.perform(confirm(BODY).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, "null"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(tokens, store);
    }

    @Test
    void bodyAccountIdAndUnknownFieldsAreRefusedBeforeAnyWrite() throws Exception {
        UUID other = UUID.randomUUID();
        mvc.perform(authenticated(BODY.replace("{", "{\"accountId\":\"" + other + "\",")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        mvc.perform(authenticated(BODY.replace("{", "{\"consentedAt\":1,")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(tokens, store);
    }

    @Test
    void missingOrMalformedFieldsAreInvalidRequest() throws Exception {
        mvc.perform(authenticated(BODY.replace(",\"consentToken\":\"" + CONSENT_TOKEN + "\"", "")))
                .andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace(BINDING, "C".repeat(64)))).andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace("interaction-uid-0001", "has space"))).andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace("\"client-42\"", "\"client 42\""))).andExpect(status().isBadRequest());
        mvc.perform(authenticated("{not json")).andExpect(status().isBadRequest());
        verifyNoInteractions(tokens, store);
    }

    @Test
    void tokenRefusalsMapToContractCodesAndWriteNothing() throws Exception {
        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.INVALID);
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("CSRF_INVALID"));

        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.EXPIRED);
        mvc.perform(authenticated(BODY)).andExpect(status().isGone())
                .andExpect(jsonPath("$.error").value("EXPIRED"));
        verifyNoInteractions(store);
    }

    @Test
    void defaultTokenPortMeansTheRouteCannotCreateAHandoff() throws Exception {
        // The G4 issuance path is not defined by the contract yet, so the production default refuses every token.
        when(tokens.consume(any())).thenAnswer(call -> ConsentConfirmTokenPort.DENY_ALL.consume(call.getArgument(0)));
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden());
        verifyNoInteractions(store);
    }

    @Test
    void nonceCollisionAfterTheTokenIsConsumedIsGeneralFailureNotAClientRetryCode() throws Exception {
        when(store.putIfAbsent(any())).thenReturn(false);
        mvc.perform(authenticated(BODY))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("GENERAL_FAILURE"));
        verify(tokens).consume(any());
    }

    @Test
    void handoffStorageFailureAfterTheTokenIsConsumedIsGeneralFailure() throws Exception {
        when(store.putIfAbsent(any())).thenThrow(new AccountStatusStoreException("down", null));
        mvc.perform(authenticated(BODY))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("GENERAL_FAILURE"));
        verify(tokens).consume(any());
    }

    /** 계약 G2 (2-a)·(3-a): 시계 이상은 소비 전과 후 모두 500 GENERAL_FAILURE이고 핸드오프를 쓰지 않는다. */
    @Test
    void anUnreliableClockIsGeneralFailureBeforeAndAfterTheTokenIsConsumed() throws Exception {
        when(mirror.read(account)).thenAnswer(read -> {
            WALL_SECONDS.set(NOW - 1);
            return Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED"));
        });
        mvc.perform(authenticated(BODY)).andExpect(status().isInternalServerError())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"error\":\"GENERAL_FAILURE\"}", true));
        verifyNoInteractions(tokens, store);

        WALL_SECONDS.set(NOW);
        reset(mirror);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(tokens.consume(any())).thenAnswer(consume -> {
            WALL_SECONDS.set(NOW - 1);
            return ConsentConfirmTokenPort.Outcome.CONSUMED;
        });
        mvc.perform(authenticated(BODY)).andExpect(status().isInternalServerError())
                .andExpect(content().json("{\"error\":\"GENERAL_FAILURE\"}", true));
        verify(tokens).consume(any());
        verifyNoInteractions(store);
    }

    @Test
    void inactiveOrNotGrantedAccountIsForbiddenAndStorageFailureIsUnavailable() throws Exception {
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "REVOKED")));
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("DEV_AI_NOT_GRANTED"));

        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));
        mvc.perform(authenticated(BODY)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(tokens, store);
    }

    private long clockNow() {
        return NOW;
    }

    /** 제품 Bearer에는 서버가 기록한 로그인 증거가 없다. 화면을 거치지 않은 직접 호출도 같은 기준으로 거부한다. */
    @Test
    void aBearerWithoutServerRecordedLoginNeedsARecentLogin() throws Exception {
        MockMvc plain = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new DelegatingFilterProxy("springSecurityFilterChain", context)).build();
        plain.perform(authenticated(BODY)).andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"error\":\"RECENT_LOGIN_REQUIRED\"}", true));
        verifyNoInteractions(tokens, store);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(IdentityHttpConfiguration.class)
    static class TestConfiguration {
        @Bean AuthService authService() { return mock(AuthService.class); }
        @Bean OAuthAuthorizationService oauthAuthorizationService() { return mock(OAuthAuthorizationService.class); }
        @Bean OAuthLoginService oauthLoginService() { return mock(OAuthLoginService.class); }
        @Bean TokenProviderPort tokenProvider() { return mock(TokenProviderPort.class); }
        @Bean AccountStatusMirrorPort mirror() { return mock(AccountStatusMirrorPort.class); }
        @Bean IdentityHandoffStorePort store() { return mock(IdentityHandoffStorePort.class); }
        @Bean ConsentConfirmTokenPort consentConfirmTokenPort() { return mock(ConsentConfirmTokenPort.class); }
        @Bean Clock clock() {
            return new Clock() {
                @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(java.time.ZoneId zone) { return this; }
                @Override public Instant instant() { return Instant.ofEpochSecond(WALL_SECONDS.get()); }
            };
        }
        @Bean tools.jackson.databind.ObjectMapper objectMapper() { return JsonMapper.builder().build(); }

        @Bean
        IdentityBridgeHandoffService handoffService(AccountStatusMirrorPort mirror, IdentityHandoffStorePort store,
                                                    ConsentConfirmTokenPort tokens, Clock clock) {
            return new IdentityBridgeHandoffService(mirror, store, tokens, clock, 45L, new SecureRandom(), false);
        }
    }

    @Test
    void nonCanonicalOrMissingScopeIsRefusedAsInvalidRequestNeverRepaired() throws Exception {
        for (String bad : new String[] {"write read", "read  write", " read write", "read write ", "read read", "", "read\u00e9"}) {
            mvc.perform(authenticated(BODY.replace("\"scope\":\"read write\"", "\"scope\":\"" + bad + "\"")))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated(BODY.replace(",\"scope\":\"read write\"", ""))).andExpect(status().isBadRequest());
    }

    @Test
    void unregisteredClientOrScopeOverTheCapIsRefusedAsInvalidRequest() throws Exception {
        mvc.perform(authenticated(BODY.replace("\"client-42\"", "\"other-client\""))).andExpect(status().isBadRequest());
        // cap은 "read write"다. 그 밖의 토큰이 하나라도 있으면 상한 초과다.
        mvc.perform(authenticated(BODY.replace("\"scope\":\"read write\"", "\"scope\":\"admin read\""))).andExpect(status().isBadRequest());
    }
}
