package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.Map;
import java.util.Set;

/**
 * Dev AI 인증 HTTP 조립. {@link DevAiAuthConfiguration}의 서비스가 있을 때만(= 기능 플래그가 켜졌을 때만) 컨트롤러와
 * 보안 필터 체인이 생긴다. 체인은 6개 경로의 POST만 맡고 인증 없이 통과시킨다(Bearer 불필요, CSRF는 Origin 검사로 대체).
 * 제품 경로·기존 Dev AI 동의 경로에는 영향이 없다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(DevAiAuthConfiguration.DevAiAuthServices.class)
@EnableWebSecurity
public class DevAiAuthHttpConfiguration {

    private static final Set<String> PATHS = Set.of(
            DevAiAuthController.SIGNUP, DevAiAuthController.VERIFY_REQUEST, DevAiAuthController.VERIFY_CONFIRM,
            DevAiAuthController.LOGIN, DevAiAuthController.REFRESH, DevAiAuthController.LOGOUT,
            DevAiGoogleController.START, DevAiGoogleController.CALLBACK);

    @Bean
    DevAiAuthController devAiAuthController(DevAiAuthConfiguration.DevAiAuthServices services, DevAiAuthProperties properties) {
        return new DevAiAuthController(services.signup(), services.verification(), services.session(),
                new DevAiOriginPolicy(properties.allowedOrigins()), new DevAiRefreshCookie(properties.sameSite()));
    }

    /** Google 로그인 경로(RPL-557). 플래그가 꺼져 있으면 Bean이 없어 두 경로는 404다. */
    @Bean
    @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    DevAiGoogleController devAiGoogleController(GoogleOidcLoginService service, DevAiAuthProperties properties,
                                                Environment environment,
                                                @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin) {
        return new DevAiGoogleController(service, new DevAiConsentClients(environment),
                new DevAiRefreshCookie(properties.sameSite()), feOrigin);
    }

    @Bean
    @Order(1)
    SecurityFilterChain devAiAuthSecurityFilterChain(HttpSecurity http, DevAiAuthProperties properties,
                                                     DevAiIpRateLimiter limiter, DevAiIpRateLimitProperties rateLimit) throws Exception {
        CorsConfigurationSource corsSource = corsSource(properties.allowedOrigins(), PATHS);
        http
                // 6개 경로는 메서드와 무관하게 이 체인이 잡는다(브라우저 preflight OPTIONS가 인증 없이 통과해야 한다).
                .securityMatcher(PATHS.toArray(String[]::new))
                // CORS는 인프라(API Gateway)가 아니라 여기서만 둔다. 둘 다 두면 헤더가 중복된다.
                .cors(cors -> cors.configurationSource(corsSource))
                .addFilterAfter(new DevAiRequestBodyLimitFilter(), CorsFilter.class)
                .addFilterAfter(new DevAiIpRateLimitFilter(authRateLimitBuckets(rateLimit),
                        Set.of(DevAiAuthController.LOGOUT, DevAiGoogleController.CALLBACK), limiter,
                        rateLimit.requireClientIp()), CorsFilter.class)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
        return http.build();
    }

    /**
     * 경로별 IP 제한 버킷(RPL-450). logout은 이미 유효한 세션의 정리 호출이라 제외한다. Google callback은 Google이 돌려보내는
     * redirect이고 state 검증으로 막히므로 제외한다. 두 경로 모두 근거는 여기 적는다.
     */
    static Map<String, DevAiIpRateLimitFilter.Bucket> authRateLimitBuckets(DevAiIpRateLimitProperties rateLimit) {
        return Map.of(
                DevAiAuthController.SIGNUP, bucket("signup", rateLimit.signup()),
                DevAiAuthController.VERIFY_REQUEST, bucket("verify-request", rateLimit.verifyRequest()),
                DevAiAuthController.VERIFY_CONFIRM, bucket("verify-confirm", rateLimit.verifyConfirm()),
                DevAiAuthController.LOGIN, bucket("login", rateLimit.login()),
                DevAiAuthController.REFRESH, bucket("refresh", rateLimit.refresh()),
                DevAiGoogleController.START, bucket("google-start", rateLimit.googleStart()));
    }

    static DevAiIpRateLimitFilter.Bucket bucket(String name, DevAiIpRateLimitProperties.Limit limit) {
        return new DevAiIpRateLimitFilter.Bucket(name, limit.limit(), limit.windowSeconds());
    }

    /**
     * 설정 allowed-origins와 정확히 일치하는 Origin만 허용한다(와일드카드 없음). 쿠키(refresh)를 쓰므로 credentials=true이고,
     * 메서드는 POST·OPTIONS, 요청 헤더는 Content-Type·Authorization만 허용한다. 응답에는 Vary: Origin이 붙는다.
     * 승인되지 않은 Origin에는 CORS 헤더를 주지 않는다. gateway-app의 DevAiCorsConfiguration(credentials=false)과는 별개다.
     */
    static CorsConfigurationSource corsSource(java.util.List<String> allowedOrigins, Set<String> paths) {
        return corsSource(allowedOrigins, paths, true);
    }

    /** credentials 여부를 경로 묶음별로 정한다. 쿠키를 쓰지 않는 경로(해제 핸드오프)는 false다(계약 2026-12-15 CORS 형태: credentials 없음). */
    static CorsConfigurationSource corsSource(java.util.List<String> allowedOrigins, Set<String> paths, boolean credentials) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(allowedOrigins.stream().filter(o -> !o.contains("*")).toList());
        cors.setAllowedMethods(java.util.List.of("POST", "OPTIONS"));
        cors.setAllowedHeaders(java.util.List.of("Content-Type", "Authorization"));
        cors.setAllowCredentials(credentials);
        cors.setMaxAge(600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        for (String path : paths) {
            source.registerCorsConfiguration(path, cors);
        }
        return source;
    }
}
