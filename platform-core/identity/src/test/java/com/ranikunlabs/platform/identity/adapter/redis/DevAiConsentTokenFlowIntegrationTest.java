package com.ranikunlabs.platform.identity.adapter.redis;


import com.ranikunlabs.platform.identity.adapter.http.IdentityHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.RecentLoginTestFilter;
import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthAuthorizationService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthLoginService;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The success path of the G4 flow with the real token store (RPL-447): issue, then confirm creates one login bridge
 * handoff, and the same token cannot be used again. Uses the same Valkey image as the other Identity Redis tests.
 */
@SpringJUnitWebConfig(DevAiConsentTokenFlowIntegrationTest.TestConfiguration.class)
@TestPropertySource(properties = {
        "platform.identity.dev-ai.consent-confirm.enabled=true",
        "platform.identity.dev-ai.fe-origin=https://devai.example",
        "platform.identity.dev-ai.consent-clients[0].client-id=client-42",
        "platform.identity.dev-ai.consent-clients[0].name=Test App",
        "platform.identity.dev-ai.consent-clients[0].scopes-cap=read write"
})
class DevAiConsentTokenFlowIntegrationTest {

    private static final GenericContainer<?> VALKEY =
            new GenericContainer<>(DockerImageName.parse(
                    "valkey/valkey:9.1.2-alpine@sha256:48332870af354a799964c0012ae1194a0bf2bf894eb508f945810596dc2d8d11"))
                    .withExposedPorts(6379);
    private static LettuceConnectionFactory connectionFactory;

    static {
        VALKEY.start();
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
    }

    // Literal paths: the HTTP controllers are package-private in adapter.http, and this test lives in adapter.redis.
    private static final String TOKEN_PATH = "/api/v1/auth/dev-ai/consent/token";
    private static final String CONFIRM_PATH = "/api/v1/auth/dev-ai/consent/confirm";
    private static final String TOKEN = "dummy-access-token";
    private static final String ORIGIN = "https://devai.example";
    private static final String BINDING = "c".repeat(64);
    private static final String INTERACTION = "interaction-uid-0001";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired WebApplicationContext context;
    @Autowired TokenProviderPort tokenProvider;
    @Autowired AccountStatusMirrorPort mirror;
    @Autowired IdentityHandoffStorePort store;
    MockMvc mvc;
    final UUID account = UUID.randomUUID();

    @BeforeAll
    static void verifyContainerRunning() {
        assertThat(VALKEY.isRunning()).isTrue();
    }

    @AfterAll
    static void stopValkey() {
        connectionFactory.destroy();
        VALKEY.stop();
    }

    @BeforeEach
    void setUp() {
        reset(tokenProvider, mirror, store);
        when(tokenProvider.validateAccessToken(TOKEN)).thenReturn(true);
        when(tokenProvider.getAccountIdFromToken(TOKEN)).thenReturn(account);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(store.putIfAbsent(any())).thenReturn(true);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(new DelegatingFilterProxy("springSecurityFilterChain", context),
                        RecentLoginTestFilter.with(1_800_000_000L, "interaction-uid-0001")).build();
    }

    private MockHttpServletRequestBuilder authenticated(String path, String body) {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("Authorization", "Bearer " + TOKEN).header(HttpHeaders.ORIGIN, ORIGIN);
    }

    private String issueToken() throws Exception {
        String body = mvc.perform(authenticated(TOKEN_PATH,
                        "{\"clientId\":\"client-42\",\"interactionUid\":\"" + INTERACTION + "\",\"scope\":\"read write\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        Map<?, ?> response = JSON.readValue(body, Map.class);
        return (String) response.get("consentToken");
    }

    private String confirmBody(String interaction, String token) {
        return "{\"clientId\":\"client-42\",\"interactionUid\":\"" + interaction + "\",\"bindingHash\":\"" + BINDING
                + "\",\"consentToken\":\"" + token + "\",\"scope\":\"read write\"}";
    }

    @Test
    void issueThenConfirmCreatesExactlyOneHandoffAndTheTokenCannotBeReused() throws Exception {
        String token = issueToken();

        mvc.perform(authenticated(CONFIRM_PATH, confirmBody(INTERACTION, token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nonce").isNotEmpty());
        verify(store, times(1)).putIfAbsent(any());

        mvc.perform(authenticated(CONFIRM_PATH, confirmBody(INTERACTION, token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("CSRF_INVALID"));
        verify(store, times(1)).putIfAbsent(any());
    }

    @Test
    void confirmWithAnotherInteractionIsRefusedBeforeTheTokenIsConsumed() throws Exception {
        String token = issueToken();

        mvc.perform(authenticated(CONFIRM_PATH, confirmBody("interaction-uid-9999", token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("RECENT_LOGIN_REQUIRED"));
        verify(store, times(0)).putIfAbsent(any());
        mvc.perform(authenticated(CONFIRM_PATH, confirmBody(INTERACTION, token))).andExpect(status().isOk());
        verify(store, times(1)).putIfAbsent(any());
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
        RedisConsentConfirmTokenAdapter redisConsentConfirmTokenAdapter() {
            StringRedisTemplate template = new StringRedisTemplate(connectionFactory);
            template.afterPropertiesSet();
            return new RedisConsentConfirmTokenAdapter(template, new SecureRandom(), Duration.ofSeconds(300));
        }

        @Bean
        IdentityBridgeHandoffService handoffService(AccountStatusMirrorPort mirror, IdentityHandoffStorePort store,
                                                    RedisConsentConfirmTokenAdapter adapter, Clock clock) {
            return new IdentityBridgeHandoffService(mirror, store, adapter, adapter, clock, 45L, new SecureRandom(), false);
        }
    }
}
