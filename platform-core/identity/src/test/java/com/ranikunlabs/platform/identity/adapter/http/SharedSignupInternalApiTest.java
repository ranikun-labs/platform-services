package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.SharedSignupProperties;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupException;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupException.Reason;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.Reservation;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.SignupState;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.SignupStateKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The internal Beta to Identity API (contract §3.11.7, D-2): credential checks, header forgery, least privilege,
 * and the fixed response shapes. The Gateway side (public internal paths are refused) is tested in gateway-app.
 */
@SpringJUnitWebConfig(SharedSignupInternalApiTest.TestConfiguration.class)
class SharedSignupInternalApiTest {

    // Dummy test-only values. They are not real secrets.
    private static final String BETA_SECRET = "test-only-dummy-beta-service-secret-0000";
    private static final String APP = "A".repeat(43);
    private static final String HASH = "a".repeat(64);
    private static final String BODY = "{\"applicationId\":\"" + APP + "\",\"ownerEmail\":\"user@example.test\","
            + "\"ticketHash\":\"" + HASH + "\",\"ticketExpiresAt\":\"2026-12-15T00:00:00Z\",\"generation\":0}";

    @Autowired WebApplicationContext context;
    @Autowired SharedSignupService service;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        reset(service);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilter(new DelegatingFilterProxy("springSecurityFilterChain", context)).build();
    }

    private static MockHttpServletRequestBuilder reserve() {
        return post(SharedSignupInternalController.RESERVE_PATH).contentType(MediaType.APPLICATION_JSON).content(BODY);
    }

    private static MockHttpServletRequestBuilder withCredentials(MockHttpServletRequestBuilder request) {
        return request.header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID).header("X-Service-Secret", BETA_SECRET);
    }

    @Test
    void missingOrWrongCredentialsAreRefusedBeforeAnyServiceCall() throws Exception {
        mvc.perform(reserve()).andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID)).andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Secret", BETA_SECRET)).andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID)
                .header("X-Service-Secret", "wrong-secret-wrong-secret-wrong-secret")).andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Id", "platform-identity").header("X-Service-Secret", BETA_SECRET))
                .andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID)
                .header("X-Service-Secret", "")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void repeatedCredentialHeadersAreAmbiguousAndRefused() throws Exception {
        mvc.perform(reserve().header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID)
                        .header("X-Service-Secret", BETA_SECRET, BETA_SECRET))
                .andExpect(status().isForbidden());
        mvc.perform(reserve().header("X-Service-Id", BetaServiceCredentialVerifier.SERVICE_ID, BetaServiceCredentialVerifier.SERVICE_ID)
                        .header("X-Service-Secret", BETA_SECRET))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void userAndGatewayIdentityHeadersNeverBecomeAServiceCallEvenWithValidCredentials() throws Exception {
        for (String[] forged : new String[][] {
                {"X-Gateway-Secret", "spoofed"}, {"Authorization", "Bearer spoofed"}, {"X-User-Id", UUID.randomUUID().toString()},
                {"X-Organization-Id", "1"}, {"X-Role", "ADMIN"}, {"X-Public-Id", "p"}}) {
            mvc.perform(withCredentials(reserve()).header(forged[0], forged[1])).andExpect(status().isForbidden());
        }
        // A Gateway-style request without service credentials is not a service either.
        mvc.perform(reserve().header("X-Gateway-Secret", "spoofed").header("X-User-Id", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void theBetaCredentialReachesOnlyTheThreeSharedSignupEndpoints() throws Exception {
        mvc.perform(withCredentials(get("/api/v1/internal/identity/claims/" + UUID.randomUUID()))).andExpect(status().isForbidden());
        mvc.perform(withCredentials(post("/api/v1/internal/anything"))).andExpect(status().isForbidden());
        mvc.perform(withCredentials(get(SharedSignupInternalController.RESERVE_PATH))).andExpect(status().isForbidden());
        mvc.perform(withCredentials(post(SharedSignupInternalController.BASE_PATH + "/other"))).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void validReserveReturnsTheStoredValuesWithNoStoreAndNeverTheSecretOrTheEmail() throws Exception {
        when(service.reserveSignup(anyString(), anyString(), anyString(), any(Instant.class), anyInt()))
                .thenReturn(new Reservation(1, HASH, Instant.parse("2026-12-15T00:00:00Z")));

        mvc.perform(withCredentials(reserve()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.generation").value(1))
                .andExpect(jsonPath("$.ticketHash").value(HASH))
                .andExpect(jsonPath("$.ticketExpiresAt").value("2026-12-15T00:00:00Z"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Cache-Control", "no-store"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(BETA_SECRET))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("user@example.test"))));
        verify(service).reserveSignup(eq(APP), eq("user@example.test"), eq(HASH), eq(Instant.parse("2026-12-15T00:00:00Z")), eq(0));
    }

    @Test
    void reissueAndStateAreWiredAndStateHidesTheAccountIdUnlessCompleted() throws Exception {
        when(service.reissueTicket(eq(APP), anyString(), eq(1), eq(HASH), any(Instant.class)))
                .thenReturn(new Reservation(2, HASH, Instant.parse("2026-12-15T00:00:00Z")));
        mvc.perform(withCredentials(post(SharedSignupInternalController.REISSUE_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":\"" + APP + "\",\"ownerEmail\":\"user@example.test\",\"generation\":1,"
                                + "\"ticketHash\":\"" + HASH + "\",\"ticketExpiresAt\":\"2026-12-15T00:00:00Z\"}")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.generation").value(2));

        UUID account = UUID.randomUUID();
        for (SignupStateKind kind : List.of(SignupStateKind.NONE, SignupStateKind.NOT_STARTED, SignupStateKind.IN_PROGRESS,
                SignupStateKind.UNKNOWN)) {
            when(service.getSignupState(eq(APP), anyString())).thenReturn(new SignupState(kind, null));
            mvc.perform(withCredentials(state()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value(kind.name().toLowerCase(java.util.Locale.ROOT)))
                    .andExpect(jsonPath("$.accountId").doesNotExist());
        }
        when(service.getSignupState(eq(APP), anyString())).thenReturn(new SignupState(SignupStateKind.COMPLETED, account));
        mvc.perform(withCredentials(state()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("completed"))
                .andExpect(jsonPath("$.accountId").value(account.toString()));
    }

    @Test
    void refusalsMapToFixedStatusesWithoutSayingWhichFieldDiffered() throws Exception {
        Object[][] cases = {
                {Reason.INVALID_REQUEST, 400, "invalid_request"}, {Reason.NOT_FOUND, 404, "not_found"},
                {Reason.CONFLICT, 409, "conflict"}, {Reason.EXPIRED, 410, "expired"}, {Reason.UNAVAILABLE, 503, "unavailable"}};
        for (Object[] row : cases) {
            when(service.reserveSignup(anyString(), anyString(), anyString(), any(Instant.class), anyInt()))
                    .thenThrow(new SharedSignupException((Reason) row[0]));
            mvc.perform(withCredentials(reserve()))
                    .andExpect(status().is((Integer) row[1]))
                    .andExpect(jsonPath("$.error").value((String) row[2]));
        }
    }

    @Test
    void malformedBodiesAreBadRequestsAndNeverReachTheService() throws Exception {
        mvc.perform(withCredentials(post(SharedSignupInternalController.RESERVE_PATH).contentType(MediaType.APPLICATION_JSON).content("{not json")))
                .andExpect(status().isBadRequest());
        mvc.perform(withCredentials(post(SharedSignupInternalController.RESERVE_PATH).contentType(MediaType.APPLICATION_JSON)
                        .content(BODY.replace("2026-12-15T00:00:00Z", "tomorrow"))))
                .andExpect(status().isBadRequest());
        verify(service, never()).reserveSignup(anyString(), anyString(), anyString(), any(Instant.class), anyInt());
    }

    @Test
    void theBetaSecretMustBeLongAndDifferentFromTheOtherServiceSecrets() {
        assertThatThrownBy(() -> new BetaServiceCredentialVerifier("short", List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("short");
        assertThatThrownBy(() -> new BetaServiceCredentialVerifier(BETA_SECRET, java.util.Arrays.asList(null, BETA_SECRET)))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(BETA_SECRET);
        BetaServiceCredentialVerifier verifier = new BetaServiceCredentialVerifier(BETA_SECRET, List.of("other-secret-other-secret-other-1"));
        assertThat(verifier.matches(BetaServiceCredentialVerifier.SERVICE_ID, BETA_SECRET)).isTrue();
        assertThat(verifier.matches(BetaServiceCredentialVerifier.SERVICE_ID, "other-secret-other-secret-other-1")).isFalse();
        assertThat(verifier.toString()).doesNotContain(BETA_SECRET);
    }

    private static MockHttpServletRequestBuilder state() {
        return post(SharedSignupInternalController.STATE_PATH).contentType(MediaType.APPLICATION_JSON)
                .content("{\"applicationId\":\"" + APP + "\",\"ownerEmail\":\"user@example.test\"}");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SharedSignupInternalHttpConfiguration.class)
    static class TestConfiguration {
        @Bean SharedSignupService sharedSignupService() { return mock(SharedSignupService.class); }

        @Bean SharedSignupProperties sharedSignupProperties() {
            SharedSignupProperties properties = new SharedSignupProperties();
            properties.setEnabled(true);
            properties.setBetaServiceSecret(BETA_SECRET);
            return properties;
        }

        @Bean tools.jackson.databind.ObjectMapper objectMapper() { return JsonMapper.builder().build(); }
    }
}
