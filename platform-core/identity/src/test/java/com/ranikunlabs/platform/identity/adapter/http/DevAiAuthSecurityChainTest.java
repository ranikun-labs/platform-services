package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실제 필터 체인(Spring Security + CORS)에서 Dev AI 6개 경로가 기존 Bearer 체인보다 앞서 잡히는지, preflight가 인증 없이
 * 통과하는지, 미승인 Origin에는 CORS 헤더가 없는지, 기능이 꺼지면 경로가 없는지 확인한다(RPL-446 검수 MINOR-2, D-1).
 */
class DevAiAuthSecurityChainTest {

    private static final String ORIGIN = "https://fe.example.test";

    /** 기능이 켜진 상태를 흉내 낸다: 서비스 묶음 Bean과 설정. 별도 구성 클래스라 @ConditionalOnBean이 보인다. */
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({DevAiAuthProperties.class, DevAiIpRateLimitProperties.class})
    static class FeatureOn {
        /** 법률 조회 Bean(RPL-393)의 의존. 기존 방식으로 만들어 이 시험의 기존 경로 동작을 바꾸지 않는다. */
        @Bean
        com.ranikunlabs.platform.identity.core.TermsCatalog devAiTermsCatalog() {
            return com.ranikunlabs.platform.identity.core.TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0");
        }

        @Bean
        DevAiAuthServices services() {
            return new DevAiAuthServices(mock(DevAiSignupService.class), mock(DevAiEmailVerificationService.class),
                    mock(DevAiSessionService.class), null);
        }
    }

    /** 기존 Bearer 체인 역할: 나머지 전부 인증 필요. Dev AI 체인(Order 1)이 먼저 잡아야 한다. */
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

    private static WebApplicationContextRunner runner(boolean on) {
        return runner(on, DevAiIpRateLimiter.ALLOW_ALL);
    }

    private static WebApplicationContextRunner runner(boolean on, DevAiIpRateLimiter limiter) {
        WebApplicationContextRunner runner = new WebApplicationContextRunner();
        runner = on
                ? runner.withUserConfiguration(FeatureOn.class, DevAiAuthHttpConfiguration.class, BearerLikeFallback.class)
                : runner.withUserConfiguration(DevAiAuthHttpConfiguration.class, BearerLikeFallback.class);
        runner = runner.withBean(DevAiIpRateLimiter.class, () -> limiter);
        return runner.withPropertyValues(
                "platform.identity.dev-ai-auth.allowed-origins[0]=" + ORIGIN,
                "platform.identity.dev-ai-auth.same-site=Lax");
    }

    private static MockMvc mvc(org.springframework.context.ApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @Test
    void rateLimitedLoginGets429WithRetryAfterBeforeReachingTheController() {
        DevAiIpRateLimiter deny = (bucket, address, limit, windowSeconds) -> new DevAiIpRateLimiter.Decision(false, 7);
        runner(true, deny).run(context -> {
            assertThat(context).hasNotFailed();
            mvc(context).perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/api/v1/auth/dev-ai/session/login")
                            .contentType(MediaType.APPLICATION_JSON).content("{}").header("Origin", ORIGIN))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().string("Retry-After", "7"))
                    .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                    .andExpect(header().string("Access-Control-Expose-Headers", "Retry-After"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                            .string("{\"error\":\"RATE_LIMITED\"}"));
        });
    }

    /**
     * 실제 체인 회귀(RPL-450 MAJOR-1, MINOR-3). URI.create로 원시 경로를 그대로 보낸다(post(String)는 템플릿 확장으로
     * %를 한 번 더 인코딩한다). 인코딩 변형은 디스패처가 실제로 여는 핸들러에 맞춰 제한되고, 판정 불가 변형은 핸들러 전에 거부된다.
     */
    @Test
    void chainRateLimitsEncodedVariantsAndRejectsUndeterminableOnes() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        DevAiIpRateLimiter deny = (bucket, address, limit, windowSeconds) -> {
            calls.incrementAndGet();
            return new DevAiIpRateLimiter.Decision(false, 7);
        };
        runner(true, deny).run(context -> {
            assertThat(context).hasNotFailed();
            for (String raw : List.of("/api/v1/auth/dev-ai/session/%6Cogin", "/api/v1/auth/dev-ai/%73ignup",
                    "/api/v1/auth/dev-ai/email-verification/%72equest")) {
                calls.set(0);
                var response = mvc(context).perform(post(java.net.URI.create(raw))
                                .contentType(MediaType.APPLICATION_JSON).content("{}").header("Origin", ORIGIN))
                        .andReturn().getResponse();
                assertThat(response.getStatus()).as(raw).isEqualTo(429);
                assertThat(response.getHeader("Retry-After")).as(raw).isEqualTo("7");
                assertThat(calls.get()).as(raw).isEqualTo(1);
            }
            for (String raw : List.of("/api/v1/auth/dev-ai/session/login;x=1", "//api/v1/auth/dev-ai/session/login",
                    "/api/v1/auth/dev-ai/session%2Flogin", "/api/v1/auth/dev-ai/session/./login")) {
                calls.set(0);
                var result = mvc(context).perform(post(java.net.URI.create(raw))
                                .contentType(MediaType.APPLICATION_JSON).content("{}").header("Origin", ORIGIN))
                        .andReturn();
                // 방화벽 거부는 400 또는 403으로 끝난다('//'는 403). 핵심은 핸들러 미도달·제한기 미호출이다.
                assertThat(result.getResponse().getStatus()).as(raw).isIn(400, 403);
                assertThat(result.getHandler()).as(raw).isNull();
                assertThat(calls.get()).as(raw).isZero();
            }
        });
    }

    /** logout은 제한 대상이 아니다: 제한기를 거치지 않고 핸들러에 도달한다. */
    @Test
    void logoutReachesTheHandlerWithoutBeingCounted() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        DevAiIpRateLimiter deny = (bucket, address, limit, windowSeconds) -> {
            calls.incrementAndGet();
            return new DevAiIpRateLimiter.Decision(false, 7);
        };
        runner(true, deny).run(context -> {
            var result = mvc(context).perform(post(java.net.URI.create("/api/v1/auth/dev-ai/session/logout"))
                            .contentType(MediaType.APPLICATION_JSON).content("{}").header("Origin", ORIGIN))
                    .andReturn();
            assertThat(result.getResponse().getStatus()).isNotEqualTo(429);
            assertThat(result.getHandler()).isNotNull();
            assertThat(calls.get()).isZero();
        });
    }

    /** session 3경로(login·refresh·logout)만 credentials=true다(계약 J.1). */
    @Test
    void sessionPathPreflightPassesWithoutAuthAndCarriesCredentialsAndVary() {
        runner(true).run(context -> {
            assertThat(context).hasNotFailed();
            for (String path : List.of("/api/v1/auth/dev-ai/session/login",
                    "/api/v1/auth/dev-ai/session/refresh", "/api/v1/auth/dev-ai/session/logout")) {
                mvc(context).perform(options(path).header("Origin", ORIGIN)
                                .header("Access-Control-Request-Method", "POST")
                                .header("Access-Control-Request-Headers", "content-type,authorization"))
                        .andExpect(status().isOk())
                        .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                        .andExpect(header().string("Access-Control-Allow-Credentials", "true"))
                        .andExpect(header().string("Access-Control-Allow-Methods", "POST,OPTIONS"))
                        .andExpect(header().stringValues("Vary", org.hamcrest.Matchers.hasItem("Origin")));
            }
        });
    }

    /**
     * 가입·인증 메일·Google 경로는 credentials 헤더가 없어야 한다(RPL-450 결함 수정). ACAO는 승인 Origin과 정확히 일치해야 하고
     * wildcard면 안 된다. preflight 자체는 인증 없이 통과한다.
     */
    @Test
    void nonSessionPathPreflightHasNoCredentialsHeaderButKeepsExactOrigin() {
        runner(true).run(context -> {
            assertThat(context).hasNotFailed();
            for (String path : List.of("/api/v1/auth/dev-ai/signup",
                    "/api/v1/auth/dev-ai/email-verification/request", "/api/v1/auth/dev-ai/email-verification/confirm",
                    "/api/v1/auth/dev-ai/google/start", "/api/v1/auth/dev-ai/google/callback")) {
                var response = mvc(context).perform(options(path).header("Origin", ORIGIN)
                                .header("Access-Control-Request-Method", "POST")
                                .header("Access-Control-Request-Headers", "content-type,authorization"))
                        .andReturn().getResponse();
                assertThat(response.getStatus()).as(path).isEqualTo(200);
                assertThat(response.getHeader("Access-Control-Allow-Origin")).as(path).isEqualTo(ORIGIN);
                assertThat(response.getHeader("Access-Control-Allow-Origin")).as(path).isNotEqualTo("*");
                assertThat(response.getHeader("Access-Control-Allow-Credentials")).as(path).isNull();
                assertThat(response.getHeader("Access-Control-Allow-Methods")).as(path).isEqualTo("POST,OPTIONS");
                assertThat(response.getHeaders("Vary")).as(path).contains("Origin");
            }
        });
    }

    @Test
    void unapprovedOriginGetsNoCorsHeadersAndWildcardOrDisallowedHeadersAreRefused() {
        runner(true).run(context -> {
            var evil = mvc(context).perform(options("/api/v1/auth/dev-ai/session/login")
                            .header("Origin", "https://evil.example.test").header("Access-Control-Request-Method", "POST"))
                    .andReturn().getResponse();
            assertThat(evil.getHeader("Access-Control-Allow-Origin")).isNull();
            assertThat(evil.getHeader("Access-Control-Expose-Headers")).isNull();
            assertThat(evil.getHeader("Access-Control-Allow-Credentials")).isNull();
            var badHeader = mvc(context).perform(options("/api/v1/auth/dev-ai/session/login")
                            .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST")
                            .header("Access-Control-Request-Headers", "x-evil"))
                    .andReturn().getResponse();
            assertThat(badHeader.getHeader("Access-Control-Allow-Origin")).isNull();
            var badMethod = mvc(context).perform(options("/api/v1/auth/dev-ai/session/login")
                            .header("Origin", ORIGIN).header("Access-Control-Request-Method", "DELETE"))
                    .andReturn().getResponse();
            assertThat(badMethod.getHeader("Access-Control-Allow-Origin")).isNull();
        });
    }

    @Test
    void thePostPathsAreCaughtByTheDevAiChainBeforeTheBearerChain() {
        runner(true).run(context -> {
            // Bearer 체인이었다면 401이다. Dev AI 체인은 인증 없이 컨트롤러까지 간다(Origin 없음이라 403 CSRF_INVALID가 아니라
            // 본문 검증으로 400/403이 나올 수 있으나 401은 아니다).
            var response = mvc(context).perform(post("/api/v1/auth/dev-ai/session/login")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"loginId\":\"a\",\"password\":\"b\"}"))
                    .andReturn().getResponse();
            // Origin이 없으니 컨트롤러가 403 CSRF_INVALID를 낸다. 응답 본문이 그 코드면 Bearer 체인(빈 401/403)이 아니라 컨트롤러까지 온 것이다.
            assertThat(response.getContentAsString()).contains("CSRF_INVALID");
            // 체인 밖 경로는 여전히 인증이 필요하다.
            assertThat(mvc(context).perform(post("/api/v1/other")).andReturn().getResponse().getStatus()).isIn(401, 403);
        });
    }

    @Test
    void oversizedBodyIsRefusedBeforeTheController() {
        runner(true).run(context -> mvc(context).perform(post("/api/v1/auth/dev-ai/signup")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"loginId\":\"" + "a".repeat(5000) + "\"}"))
                .andExpect(status().isPayloadTooLarge()));
    }

    @Test
    void whenTheFeatureIsOffThePathsAndCorsDoNotExist() {
        runner(false).run(context -> {
            assertThat(context).doesNotHaveBean(DevAiAuthController.class);
            var response = mvc(context).perform(options("/api/v1/auth/dev-ai/session/login")
                            .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST"))
                    .andReturn().getResponse();
            assertThat(response.getHeader("Access-Control-Allow-Origin")).isNull();
            assertThat(response.getStatus()).isIn(401, 403, 404);
            assertThat(mvc(context).perform(post("/api/v1/auth/dev-ai/session/login")
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus()).isIn(401, 403, 404);
        });
    }
}
