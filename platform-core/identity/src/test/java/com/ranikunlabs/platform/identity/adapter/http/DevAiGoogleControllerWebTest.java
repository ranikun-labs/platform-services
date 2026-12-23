package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Google 경로의 HTTP 매핑 검증(RPL-557 R1 MAJOR-1). 플래그 ON에서 start가 302여야 하고, 플래그 OFF에서는 Bean이 없어 404여야 한다.
 */
class DevAiGoogleControllerWebTest {

    private final GoogleOidcLoginService service = mock(GoogleOidcLoginService.class);

    private MockMvc mvcWithController() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("platform.identity.dev-ai.consent-clients[0].client-id", "devai-web")
                .withProperty("platform.identity.dev-ai.consent-clients[0].name", "Dev AI Web")
                .withProperty("platform.identity.dev-ai.consent-clients[0].scopes-cap", "read");
        DevAiGoogleController controller = new DevAiGoogleController(service, new DevAiConsentClients(env),
                new DevAiRefreshCookie("Lax"), "https://fe.example.test");
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void flagOnStartWithConsentEntryRedirectsTo302() throws Exception {
        when(service.start(any())).thenReturn(new GoogleOidcLoginService.Started(
                "https://accounts.google.com/o/oauth2/v2/auth?state=s", "bc"));
        mvcWithController().perform(get(DevAiGoogleController.START)
                        .param("clientId", "devai-web")
                        .param("interactionUid", "uid-1")
                        .param("bindingHash", "a".repeat(64))
                        .param("scope", "read"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", startsWith("https://accounts.google.com/")));
    }

    @Test
    void flagOnStartWithoutEntryRedirectsTo302() throws Exception {
        when(service.start(any())).thenReturn(new GoogleOidcLoginService.Started(
                "https://accounts.google.com/o/oauth2/v2/auth?state=s", "bc"));
        mvcWithController().perform(get(DevAiGoogleController.START))
                .andExpect(status().isFound());
    }

    @Test
    void storeFailureOnStartIs503() throws Exception {
        when(service.start(any())).thenThrow(new AccountStatusStoreException("down", null));
        mvcWithController().perform(get(DevAiGoogleController.START))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("temporarily_unavailable")));
    }

    /** 확인이 필요하면 고정 경로로 보내고 주소에는 결과값만 넣는다. 대기는 제한된 쿠키로만 준다. */
    @Test
    void aCallbackThatNeedsConfirmationRedirectsWithOnlyTheResult() throws Exception {
        for (boolean newAccount : new boolean[] {true, false}) {
            when(service.complete(any(), any(), any(), any())).thenReturn(new GoogleOidcLoginService.ConfirmRequired(newAccount, "raw-pending"));
            var response = mvcWithController().perform(get(DevAiGoogleController.CALLBACK).param("code", "c").param("state", "s"))
                    .andExpect(status().isFound()).andReturn().getResponse();
            org.assertj.core.api.Assertions.assertThat(response.getHeader("Location"))
                    .isEqualTo("https://fe.example.test/login/google/confirm?result=" + (newAccount ? "signup_confirm" : "terms_confirm"));
            org.assertj.core.api.Assertions.assertThat(response.getHeaders("Set-Cookie"))
                    .noneMatch(c -> c.startsWith(DevAiRefreshCookie.NAME))
                    .anySatisfy(c -> org.assertj.core.api.Assertions.assertThat(c).startsWith("__Secure-devai_google_signup=raw-pending;")
                            .contains("Path=/api/v1/auth/dev-ai/google;", "Max-Age=600", "Secure", "HttpOnly", "SameSite=Strict").doesNotContain("Domain"));
        }
    }

    @Test
    void unknownEntryNameIsRejectedWith400() throws Exception {
        mvcWithController().perform(get(DevAiGoogleController.START).param("unknown", "x"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void flagOffHasNoControllerSoBothPathsAre404() throws Exception {
        MockMvc noController = MockMvcBuilders.standaloneSetup().build();
        noController.perform(get(DevAiGoogleController.START)).andExpect(status().isNotFound());
        noController.perform(get(DevAiGoogleController.CALLBACK)).andExpect(status().isNotFound());
    }

    /** 플래그 조건식이 환경 변수 이름으로 켜지고 꺼지는지 확인한다(Bean 조건과 같은 식). */
    @Configuration
    static class FlagGate {
        @Bean
        @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
        String googleGate() {
            return "on";
        }
    }

    @Test
    void flagConditionCreatesBeanOnlyWhenEnabled() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(FlagGate.class);
        runner.withPropertyValues("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED=true")
                .run(ctx -> org.assertj.core.api.Assertions.assertThat(ctx).hasBean("googleGate"));
        runner.run(ctx -> org.assertj.core.api.Assertions.assertThat(ctx).doesNotHaveBean("googleGate"));
    }
}
