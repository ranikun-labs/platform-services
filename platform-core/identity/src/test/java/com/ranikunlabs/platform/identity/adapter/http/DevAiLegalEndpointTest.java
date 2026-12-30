package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.adapter.devai.LegalPolicyFile;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import jakarta.servlet.Filter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/**
 * 공개 법률 조회 주소(RPL-393)를 실제 보안 체인과 CORS로 확인한다. 응답 모양, 시행 전후 전환, 404(기존 방식),
 * 503(시행 중 문서 없음), 인증 없이 통과, credentials 미허용, 미승인 Origin에 CORS 헤더 없음, no-store.
 */
class DevAiLegalEndpointTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String OTHER_ORIGIN = "https://evil.example.test";
    private static final String H1 = "a".repeat(64);
    private static final String H2 = "b".repeat(64);
    private static final String H3 = "c".repeat(64);
    private static final String H4 = "d".repeat(64);

    private static final String VALID = "{\"documents\":["
            + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1)
            + "," + doc("terms", "1.1", "2026-03-01T00:00:00+09:00", false, H2)
            + "," + doc("privacy", "1.1", "2026-01-01T00:00:00+09:00", false, H3)
            + "," + doc("privacy", "1.2", "2026-03-01T00:00:00+09:00", false, H4)
            + "]}";
    private static final String FUTURE_ONLY = "{\"documents\":["
            + doc("terms", "1.0", "2027-01-01T00:00:00+09:00", true, H1) + ","
            + doc("privacy", "1.0", "2027-01-01T00:00:00+09:00", false, H3) + "]}";

    private static final Instant BEFORE_SWITCH = Instant.parse("2026-02-28T14:59:59Z");

    /** 기능이 켜진 상태: 서비스 묶음 Bean. */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({DevAiAuthProperties.class, DevAiIpRateLimitProperties.class})
    static class FeatureOn {
        @Bean
        DevAiAuthConfiguration.DevAiAuthServices services() {
            return new DevAiAuthConfiguration.DevAiAuthServices(mock(DevAiSignupService.class),
                    mock(DevAiEmailVerificationService.class), mock(DevAiSessionService.class), null);
        }
    }

    /** 기존 Bearer 체인 역할: 나머지 전부 인증 필요. 법률 조회는 Dev AI 체인이 먼저 잡아 인증 없이 통과시켜야 한다. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
    static class BearerLikeFallback {
        @Bean
        @Order(100)
        SecurityFilterChain bearerLike(HttpSecurity http) throws Exception {
            http.authorizeHttpRequests(a -> a.anyRequest().authenticated());
            return http.build();
        }
    }

    private static WebApplicationContextRunner runner(TermsCatalog catalog) {
        return new WebApplicationContextRunner()
                .withUserConfiguration(FeatureOn.class, DevAiAuthHttpConfiguration.class, BearerLikeFallback.class)
                .withBean(DevAiIpRateLimiter.class, () -> DevAiIpRateLimiter.ALLOW_ALL)
                .withBean(TermsCatalog.class, () -> catalog)
                .withBean(Clock.class, () -> Clock.fixed(BEFORE_SWITCH, ZoneOffset.UTC))
                .withPropertyValues(
                        "platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN,
                        "platform.identity.dev-ai-auth.same-site=Lax");
    }

    private static MockMvc mvc(ApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @Test
    void currentDocumentsAreReturnedWithoutCredentialsAndNoStore() {
        runner(TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID))).run(context -> {
            MvcResult result = mvc(context).perform(get(DevAiLegalController.CURRENT).header("Origin", ORIGIN)).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            String body = result.getResponse().getContentAsString();
            assertThat(body).contains("\"serverTime\":\"2026-02-28T14:59:59Z\"");
            assertThat(body).contains("\"terms\":{\"version\":\"1.0\",\"effectiveAt\":\"2025-12-31T15:00:00Z\",\"sha256\":\"" + H1
                    + "\",\"reagree\":true}");
            assertThat(body).contains("\"privacy\":{\"version\":\"1.1\",\"effectiveAt\":\"2025-12-31T15:00:00Z\",\"sha256\":\"" + H3 + "\"}");
            assertThat(body).contains("{\"type\":\"terms\",\"version\":\"1.1\"");
            assertThat(body).contains("{\"type\":\"privacy\",\"version\":\"1.2\"");
            // 계정이나 내부 정보는 없다.
            assertThat(body).doesNotContain("accountId", "email", "identity", "token");
            assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
            assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ORIGIN);
            assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
        });
    }

    @Test
    void atTheEffectiveInstantTheNewTermsAndNoticeAreCurrent() {
        Clock atSwitch = Clock.fixed(Instant.parse("2026-02-28T15:00:00Z"), ZoneOffset.UTC);
        var catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        var runner = new WebApplicationContextRunner()
                .withUserConfiguration(FeatureOn.class, DevAiAuthHttpConfiguration.class, BearerLikeFallback.class)
                .withBean(DevAiIpRateLimiter.class, () -> DevAiIpRateLimiter.ALLOW_ALL)
                .withBean(TermsCatalog.class, () -> catalog)
                .withBean(Clock.class, () -> atSwitch)
                .withPropertyValues("platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN);
        runner.run(context -> {
            String body = mvc(context).perform(get(DevAiLegalController.CURRENT)).andReturn().getResponse().getContentAsString();
            assertThat(body).contains("\"terms\":{\"version\":\"1.1\"");
            assertThat(body).contains("\"privacy\":{\"version\":\"1.2\"");
            assertThat(body).contains("\"upcoming\":[]");
        });
    }

    @Test
    void noDocumentInEffectAnswers503AndNotCatalogAnswers404() {
        runner(TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(FUTURE_ONLY))).run(context -> {
            assertThat(mvc(context).perform(get(DevAiLegalController.CURRENT)).andReturn().getResponse().getStatus()).isEqualTo(503);
        });
        runner(TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0")).run(context -> {
            var response = mvc(context).perform(get(DevAiLegalController.CURRENT)).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getContentAsString()).doesNotContain("terms").doesNotContain("sha256");
        });
    }

    @Test
    void preflightAllowsTheApprovedOriginWithoutCredentialsAndRefusesOthers() {
        runner(TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID))).run(context -> {
            var ok = mvc(context).perform(options(DevAiLegalController.CURRENT).header("Origin", ORIGIN)
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")).andReturn().getResponse();
            assertThat(ok.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ORIGIN);
            assertThat(ok.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();

            var evil = mvc(context).perform(options(DevAiLegalController.CURRENT).header("Origin", OTHER_ORIGIN)
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")).andReturn().getResponse();
            assertThat(evil.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();

            var simpleEvil = mvc(context).perform(get(DevAiLegalController.CURRENT).header("Origin", OTHER_ORIGIN))
                    .andReturn().getResponse();
            assertThat(simpleEvil.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
        });
    }

    private static String doc(String type, String version, String effectiveAt, boolean reagree, String sha) {
        return "{\"type\":\"" + type + "\",\"version\":\"" + version + "\",\"effectiveAt\":\"" + effectiveAt
                + "\",\"reagree\":" + reagree + ",\"sha256\":\"" + sha + "\"}";
    }
}
