package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthAuthorizationService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthLoginService;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The disconnect start endpoint when the feature is ON (contract §10.2.b steps 2 and 3). */
@SpringJUnitWebConfig(DisconnectHandoffControllerTest.TestConfiguration.class)
@TestPropertySource(properties = "platform.identity.disconnect.enabled=true")
class DisconnectHandoffControllerTest {

    private static final String TOKEN = "dummy-access-token";
    private static final String BINDING = "c".repeat(64);
    private static final String BODY = "{\"clientId\":\"client-42\",\"disconnectKey\":\"disconnect-key-0001\","
            + "\"bindingHash\":\"" + BINDING + "\",\"interactionUid\":\"interaction-uid-0001\"}";

    @Autowired WebApplicationContext context;
    @Autowired TokenProviderPort tokenProvider;
    @Autowired AccountStatusMirrorPort mirror;
    @Autowired IdentityHandoffStorePort store;
    MockMvc mvc;
    final UUID account = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        reset(tokenProvider, mirror, store);
        when(tokenProvider.validateAccessToken(TOKEN)).thenReturn(true);
        when(tokenProvider.getAccountIdFromToken(TOKEN)).thenReturn(account);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, null)));
        when(store.putIfAbsent(any())).thenReturn(true);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new DelegatingFilterProxy("springSecurityFilterChain", context)).build();
    }

    private MockHttpServletRequestBuilder start(String body) {
        return post(DisconnectHandoffController.PATH).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MockHttpServletRequestBuilder authenticated(String body) {
        return start(body).header("Authorization", "Bearer " + TOKEN);
    }

    @Test
    void bearerIsRequiredAndNothingIsWrittenWithoutIt() throws Exception {
        mvc.perform(start(BODY)).andExpect(status().isUnauthorized());
        mvc.perform(start(BODY).header("Authorization", "Bearer not-the-token")).andExpect(status().isUnauthorized());
        verifyNoInteractions(store);
    }

    @Test
    void validRequestStoresADisconnectRecordForTheAuthenticatedAccountAndReturnsTheNonceOnce() throws Exception {
        mvc.perform(authenticated(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nonce").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNumber())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        ArgumentCaptor<HandoffRecord> captor = ArgumentCaptor.forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();
        assertThat(record.purpose()).isEqualTo("disconnect");
        assertThat(record.accountId()).isEqualTo(account);
        assertThat(record.clientId()).isEqualTo("client-42");
        assertThat(record.disconnectKey()).isEqualTo("disconnect-key-0001");
        assertThat(record.bindingHash()).isEqualTo(BINDING);
        assertThat(record.interactionUid()).isEqualTo("interaction-uid-0001");
        assertThat(record.consentedAt()).isZero();
    }

    /** 공식 앱 주소(RPL-605)도 같은 경로로 해제한다. 값은 글자 그대로 저장돼 OAuth 서버의 소비 조건과 맞는다. */
    @Test
    void anOfficialAddressIsStoredUnchanged() throws Exception {
        mvc.perform(authenticated(BODY.replace("client-42", DevAiConsentClients.CHATGPT_OFFICIAL))).andExpect(status().isOk());
        ArgumentCaptor<HandoffRecord> captor = ArgumentCaptor.forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        assertThat(captor.getValue().clientId()).isEqualTo("https://chatgpt.com/oauth/client.json");
    }

    @Test
    void anAccountIdInTheBodyIsIgnoredBecauseTheBearerTokenDecides() throws Exception {
        UUID other = UUID.randomUUID();
        mvc.perform(authenticated(BODY.replace("{", "{\"accountId\":\"" + other + "\",")))
                .andExpect(status().isOk());
        ArgumentCaptor<HandoffRecord> captor = ArgumentCaptor.forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        assertThat(captor.getValue().accountId()).isEqualTo(account);
    }

    @Test
    void missingOrMalformedDisconnectKeyIsRefusedWithoutWriting() throws Exception {
        mvc.perform(authenticated(BODY.replace("\"disconnectKey\":\"disconnect-key-0001\",", "")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("invalid_request"));
        mvc.perform(authenticated(BODY.replace("disconnect-key-0001", "has space")))
                .andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace("\"disconnectKey\":\"disconnect-key-0001\"", "\"disconnectKey\":null")))
                .andExpect(status().isBadRequest());
        mvc.perform(authenticated("{not json")).andExpect(status().isBadRequest());
        verifyNoInteractions(store);
    }

    @Test
    void malformedBindingAndMissingInteractionAreRefused() throws Exception {
        mvc.perform(authenticated(BODY.replace(BINDING, "C".repeat(64)))).andExpect(status().isBadRequest());
        mvc.perform(authenticated(BODY.replace("\"interactionUid\":\"interaction-uid-0001\"", "\"interactionUid\":\"\"")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(store);
    }

    @Test
    void inactiveAccountIsForbiddenAndStorageFailureIsUnavailable() throws Exception {
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 2, 1L, 1L)));
        mvc.perform(authenticated(BODY)).andExpect(status().isForbidden());

        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));
        mvc.perform(authenticated(BODY)).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(store);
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
        @Bean Clock clock() { return Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC); }
        @Bean tools.jackson.databind.ObjectMapper objectMapper() { return JsonMapper.builder().build(); }

        @Bean
        IdentityBridgeHandoffService handoffService(AccountStatusMirrorPort mirror, IdentityHandoffStorePort store, Clock clock) {
            return new IdentityBridgeHandoffService(mirror, store, clock, 45L, new SecureRandom(), true);
        }
    }
}
