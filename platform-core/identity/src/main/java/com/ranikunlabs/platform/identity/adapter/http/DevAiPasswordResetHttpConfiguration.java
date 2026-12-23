package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.filter.CorsFilter;

import java.util.Map;
import java.util.Set;

/**
 * 비밀번호 재설정 두 경로의 HTTP 조립(부록 P.2). 인증 없이 받으며 CORS는 승인 Origin만, credentials 없이 허용한다.
 * 재설정 스위치가 꺼져 있으면 이 체인이 두 경로를 직접 404로 끝낸다. 다른 체인의 401과 섞이지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(DevAiAuthConfiguration.DevAiAuthServices.class)
@EnableWebSecurity
public class DevAiPasswordResetHttpConfiguration {

    private static final String SWITCH = "platform.identity.dev-ai-auth.password-reset.enabled";
    private static final Set<String> PATHS = Set.of(DevAiPasswordResetController.REQUEST, DevAiPasswordResetController.CONFIRM);

    /** 주소별 제한(부록 P.4): 요청 10분에 5회, 확인 1분에 20회. */
    private static final Map<String, DevAiIpRateLimitFilter.Bucket> BUCKETS = Map.of(
            DevAiPasswordResetController.REQUEST, new DevAiIpRateLimitFilter.Bucket("password-reset-request", 5, 600),
            DevAiPasswordResetController.CONFIRM, new DevAiIpRateLimitFilter.Bucket("password-reset-confirm", 20, 60));

    @Bean
    @ConditionalOnProperty(name = SWITCH, havingValue = "true")
    DevAiPasswordResetController devAiPasswordResetController(DevAiPasswordResetService service, DevAiAuthProperties properties) {
        return new DevAiPasswordResetController(service, new DevAiOriginPolicy(properties.allowedOrigins()));
    }

    @Bean
    @Order(1)
    @ConditionalOnProperty(name = SWITCH, havingValue = "true")
    SecurityFilterChain devAiPasswordResetSecurityFilterChain(HttpSecurity http, DevAiAuthProperties properties,
                                                              DevAiIpRateLimiter limiter,
                                                              DevAiIpRateLimitProperties rateLimit) throws Exception {
        var cors = DevAiAuthHttpConfiguration.corsSource(properties.allowedOrigins(), PATHS, false);
        return http
                .securityMatcher(PATHS.toArray(String[]::new))
                .cors(config -> config.configurationSource(cors))
                .addFilterAfter(new DevAiRequestBodyLimitFilter(), CorsFilter.class)
                .addFilterAfter(new DevAiIpRateLimitFilter(BUCKETS, Set.of(), limiter, rateLimit.requireClientIp()), CorsFilter.class)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll())
                .build();
    }

    @Bean
    @Order(1)
    @ConditionalOnProperty(name = SWITCH, havingValue = "false", matchIfMissing = true)
    SecurityFilterChain devAiPasswordResetClosedFilterChain(HttpSecurity http) throws Exception {
        return http
                .securityMatcher(PATHS.toArray(String[]::new))
                .csrf(csrf -> csrf.disable())
                .addFilterBefore((request, response, chain) ->
                        ((HttpServletResponse) response).setStatus(HttpServletResponse.SC_NOT_FOUND), CorsFilter.class)
                .build();
    }
}
