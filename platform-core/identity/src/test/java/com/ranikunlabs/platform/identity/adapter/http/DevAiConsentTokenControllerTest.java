package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthAuthorizationService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthLoginService;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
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

/** The consent token issuance endpoint when the consent-confirm feature is ON (contract §10.2 G4, RPL-447). */
@SpringJUnitWebConfig(DevAiConsentTokenControllerTest.TestConfiguration.class)
@TestPropertySource(properties = {
        "platform.identity.dev-ai.consent-confirm.enabled=true",
        "platform.identity.dev-ai.fe-origin=https://devai.example",
        "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
        "platform.identity.dev-ai.consent-clients[0].name=Test App",
        "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write",
        "platform.identity.dev-ai.consent-clients[1].client-id=https://chatgpt.com/oauth/client.json",
        "platform.identity.dev-ai.consent-clients[1].name=ChatGPT",
        "platform.identity.dev-ai.consent-clients[1].scopes-cap=read"
})
class DevAiConsentTokenControllerTest {

    private static final String TOKEN = "dummy-access-token";

    private static String sha256Hex(String value) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    private static final String ORIGIN = "https://devai.example";
    private static final String ISSUED = "i".repeat(43);
    private static final String BODY = "{\"clientId\":\"client-42\",\"interactionUid\":\"interaction-uid-0001\",\"scope\":\"read write\"}";

    @Autowired WebApplicationContext context;
    @Autowired TokenProviderPort tokenProvider;
    @Autowired AccountStatusMirrorPort mirror;
    @Autowired IdentityHandoffStorePort store;
    @Autowired ConsentConfirmTokenPort tokens;
    @Autowired ConsentConfirmTokenIssuePort issuer;
    MockMvc mvc;
    final UUID account = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        reset(tokenProvider, mirror, store, tokens, issuer);
        when(tokenProvider.validateAccessToken(TOKEN)).thenReturn(true);
        when(tokenProvider.getAccountIdFromToken(TOKEN)).thenReturn(account);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(issuer.issue(any(), any(), any(), any(), any())).thenReturn(ISSUED);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(new DelegatingFilterProxy("springSecurityFilterChain", context),
                        RecentLoginTestFilter.with(1_800_000_000L, "interaction-uid-0001")).build();
    }

    private MockHttpServletRequestBuilder issue(String body) {
        return post(DevAiConsentTokenController.PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder authenticated(String body) {
        return issue(body).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, ORIGIN);
    }

    @Test
    void bearerIsRequiredAndNothingIsIssuedWithoutIt() throws Exception {
        mvc.perform(issue(BODY).header(HttpHeaders.ORIGIN, ORIGIN)).andExpect(status().isUnauthorized());
        mvc.perform(issue(BODY).header("Authorization", "Bearer not-the-token").header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(issuer);
    }

    @Test
    void wrongOrMissingOriginIsCsrfRefusedAndNothingIsIssued() throws Exception {
        mvc.perform(issue(BODY).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF_INVALID"));
        mvc.perform(issue(BODY).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF_INVALID"));
        mvc.perform(issue(BODY).header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, "null"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(issuer);
    }

    /** 공식 앱 주소(RPL-605): 표에 있는 주소만 동의를 받는다. 표에 없는 공식 주소와 비슷한 주소는 400이다. */
    @Test
    void anOfficialAddressIsAcceptedOnlyWhenTheTableHasIt() throws Exception {
        String body = "{\"clientId\":\"%s\",\"interactionUid\":\"interaction-uid-0001\",\"scope\":\"%s\"}";
        for (String refused : new String[] {"https://claude.ai/oauth/mcp-oauth-client-metadata", "https://chatgpt.com/oauth/client.json/",
                "http://chatgpt.com/oauth/client.json"}) {
            mvc.perform(authenticated(body.formatted(refused, "read"))).andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated(body.formatted("https://chatgpt.com/oauth/client.json", "read write"))).andExpect(status().isBadRequest());
        verifyNoInteractions(issuer);
        mvc.perform(authenticated(body.formatted("https://chatgpt.com/oauth/client.json", "read")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.client.name").value("ChatGPT")).andExpect(jsonPath("$.client.scopes").value("read"));
        verify(issuer).issue(eq(account), eq("https://chatgpt.com/oauth/client.json"), any(), any(), any());
    }

    @Test
    void validRequestReturnsTheTokenOnceWithNoStoreHeadersAndTheContractLifetime() throws Exception {
        mvc.perform(authenticated(BODY))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"consentToken\":\"" + ISSUED + "\",\"expiresIn\":300,\"client\":{\"name\":\"Test App\",\"scopes\":\"read write\"}}", true))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        verify(issuer).issue(eq(account), eq("client-42"), eq("interaction-uid-0001"), eq(sha256Hex("devai-jti:" + RecentLoginTestFilter.JTI)), eq("read write"));
    }

    @Test
    void bodyWithAnyFieldOtherThanTheTwoContractFieldsIsRefusedBeforeIssuance() throws Exception {
        UUID other = UUID.randomUUID();
        mvc.perform(authenticated(BODY.replace("{", "{\"accountId\":\"" + other + "\",")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        mvc.perform(authenticated(BODY.replace("{", "{\"bindingHash\":\"" + "c".repeat(64) + "\",")))
                .andExpect(status().isBadRequest());
        mvc.perform(authenticated("{\"clientId\":\"client-42\"}")).andExpect(status().isBadRequest());
        mvc.perform(authenticated("{not json")).andExpect(status().isBadRequest());
        verifyNoInteractions(issuer);
    }

    @Test
    void malformedClientOrInteractionIsInvalidRequest() throws Exception {
        mvc.perform(authenticated(BODY.replace("\"client-42\"", "\"client 42\""))).andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace("interaction-uid-0001", "has space"))).andExpect(status().isBadRequest());
        verifyNoInteractions(issuer);
    }

    @Test
    void inactiveOrNotGrantedAccountIsForbiddenAndNothingIsIssued() throws Exception {
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "REVOKED")));
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("DEV_AI_NOT_GRANTED"));

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 1, null, null, "GRANTED")));
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden());

        when(mirror.read(account)).thenReturn(Optional.empty());
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden());
        verifyNoInteractions(issuer);
    }

    @Test
    void mirrorOrTokenStoreFailureIsUnavailableWithNoToken() throws Exception {
        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));
        mvc.perform(authenticated(BODY)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("unavailable"));

        // doReturn, not when(...): the mirror is still stubbed to throw, so calling it inside when(...) would throw here.
        doReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")))
                .when(mirror).read(account);
        when(issuer.issue(any(), any(), any(), any(), any())).thenThrow(new ConsentConfirmTokenStoreUnavailableException("down", null));
        mvc.perform(authenticated(BODY)).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("consentToken"))));
    }

    /** 제품 Bearer에는 서버가 기록한 로그인 증거가 없다. 화면을 거치지 않은 직접 호출도 같은 기준으로 거부한다. */
    @Test
    void aBearerWithoutServerRecordedLoginNeedsARecentLogin() throws Exception {
        MockMvc plain = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new DelegatingFilterProxy("springSecurityFilterChain", context)).build();
        plain.perform(authenticated(BODY)).andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("{\"error\":\"RECENT_LOGIN_REQUIRED\"}", true));
        verifyNoInteractions(issuer);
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
        @Bean ConsentConfirmTokenIssuePort consentConfirmTokenIssuePort() { return mock(ConsentConfirmTokenIssuePort.class); }
        @Bean Clock clock() { return Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC); }
        @Bean tools.jackson.databind.ObjectMapper objectMapper() { return JsonMapper.builder().build(); }

        @Bean
        IdentityBridgeHandoffService handoffService(AccountStatusMirrorPort mirror, IdentityHandoffStorePort store,
                                                    ConsentConfirmTokenPort tokens, ConsentConfirmTokenIssuePort issuer,
                                                    Clock clock) {
            return new IdentityBridgeHandoffService(mirror, store, tokens, issuer, clock, 45L, new SecureRandom(), false);
        }
    }

    @Test
    void nonCanonicalOrMissingScopeIsRefusedAndNothingIsIssued() throws Exception {
        for (String bad : new String[] {"write read", "read  write", "read read", "", "bad/scope"}) {
            mvc.perform(authenticated(BODY.replace("\"scope\":\"read write\"", "\"scope\":\"" + bad + "\"")))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated(BODY.replace(",\"scope\":\"read write\"", ""))).andExpect(status().isBadRequest());
        verify(issuer, org.mockito.Mockito.never()).issue(any(), any(), any(), any(), any());
    }

    @Test
    void unregisteredClientOrScopeOverTheCapIsRefusedAsInvalidRequest() throws Exception {
        mvc.perform(authenticated(BODY.replace("\"client-42\"", "\"other-client\""))).andExpect(status().isBadRequest());
        // cap은 "read write"다. 그 밖의 토큰이 하나라도 있으면 상한 초과다.
        mvc.perform(authenticated(BODY.replace("\"scope\":\"read write\"", "\"scope\":\"admin read\""))).andExpect(status().isBadRequest());
    }
}
