package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.AuthService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthAuthorizationService;
import com.ranikunlabs.platform.identity.application.oauth.OAuthLoginService;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Default configuration: the consent confirm endpoint does not exist, for authenticated and anonymous callers alike. */
@SpringJUnitWebConfig(DevAiConsentConfirmOffTest.TestConfiguration.class)
class DevAiConsentConfirmOffTest {

    @Autowired WebApplicationContext context;
    @Autowired TokenProviderPort tokenProvider;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(tokenProvider.validateAccessToken("dummy-access-token")).thenReturn(true);
        when(tokenProvider.getAccountIdFromToken("dummy-access-token")).thenReturn(UUID.randomUUID());
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new DelegatingFilterProxy("springSecurityFilterChain", context)).build();
    }

    @Test
    void featureOffMeansNoRouteAndNoBean() throws Exception {
        assertThat(context.getBeansOfType(DevAiConsentConfirmController.class)).isEmpty();
        mvc.perform(post(DevAiConsentConfirmController.PATH).contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header(HttpHeaders.ORIGIN, "https://devai.example"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(DevAiConsentConfirmController.PATH).contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header("Authorization", "Bearer dummy-access-token"))
                .andExpect(status().isNotFound());
    }

    @Test
    void featureOffMeansNoConsentTokenRouteAndNoBean() throws Exception {
        assertThat(context.getBeansOfType(DevAiConsentTokenController.class)).isEmpty();
        mvc.perform(post(DevAiConsentTokenController.PATH).contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header(HttpHeaders.ORIGIN, "https://devai.example"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(DevAiConsentTokenController.PATH).contentType(MediaType.APPLICATION_JSON).content("{}")
                        .header("Authorization", "Bearer dummy-access-token"))
                .andExpect(status().isNotFound());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(IdentityHttpConfiguration.class)
    static class TestConfiguration {
        @Bean AuthService authService() { return mock(AuthService.class); }
        @Bean OAuthAuthorizationService oauthAuthorizationService() { return mock(OAuthAuthorizationService.class); }
        @Bean OAuthLoginService oauthLoginService() { return mock(OAuthLoginService.class); }
        @Bean TokenProviderPort tokenProvider() { return mock(TokenProviderPort.class); }
        @Bean Clock clock() { return Clock.systemUTC(); }
        @Bean tools.jackson.databind.ObjectMapper objectMapper() { return JsonMapper.builder().build(); }
    }
}
