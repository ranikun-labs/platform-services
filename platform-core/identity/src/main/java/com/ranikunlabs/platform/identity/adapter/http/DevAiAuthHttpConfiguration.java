package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Clock;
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
            DevAiGoogleController.START, DevAiGoogleController.CALLBACK,
            DevAiGoogleSignupController.VIEW, DevAiGoogleSignupController.CONFIRM, DevAiGoogleSignupController.DISCONNECT_ACCESS,
            DevAiLegalController.CURRENT);

    /** refresh 쿠키를 주고받는 session 3경로만 credentials를 허용한다(계약 J.1, RPL-450). */
    private static final Set<String> CREDENTIAL_PATHS = Set.of(
            DevAiAuthController.LOGIN, DevAiAuthController.REFRESH, DevAiAuthController.LOGOUT);

    /** 쿠키를 쓰지 않는 경로: 가입·인증 메일 경로와 Google 최상위 이동(GET)은 credentials를 열지 않는다. */
    private static final Set<String> NO_CREDENTIAL_PATHS = Set.of(
            DevAiAuthController.SIGNUP, DevAiAuthController.VERIFY_REQUEST, DevAiAuthController.VERIFY_CONFIRM,
            DevAiGoogleController.START, DevAiGoogleController.CALLBACK);

    @Bean
    DevAiAuthController devAiAuthController(DevAiAuthConfiguration.DevAiAuthServices services, DevAiAuthProperties properties) {
        return new DevAiAuthController(services.signup(), services.verification(), services.session(),
                new DevAiOriginPolicy(properties.allowedOrigins()), new DevAiRefreshCookie(properties.sameSite()),
                properties.signupEnabled());
    }

    /** 공개 법률 조회(RPL-393). 카탈로그 방식이 아니면 이 Bean은 404만 돌려준다. */
    @Bean
    DevAiLegalController devAiLegalController(TermsCatalog terms, ObjectProvider<Clock> clockProvider) {
        return new DevAiLegalController(terms, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /** Google 로그인 경로(RPL-557). 플래그가 꺼져 있으면 Bean이 없고 {@link DevAiGoogleClosedController}가 시작 경로만 맡는다. */
    @Bean
    @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    DevAiGoogleController devAiGoogleController(GoogleOidcLoginService service, DevAiAuthProperties properties,
                                                Environment environment,
                                                @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin) {
        return new DevAiGoogleController(service, new DevAiConsentClients(environment),
                new DevAiRefreshCookie(properties.sameSite()), feOrigin);
    }

    /** Google이 꺼져 있을 때의 시작 경로. Google 설정이나 서비스는 쓰지 않는다. */
    @Bean
    @ConditionalOnExpression("!${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    DevAiGoogleClosedController devAiGoogleClosedController(@Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin) {
        return new DevAiGoogleClosedController(feOrigin);
    }

    /** Google 가입 확인(부록 O). Google 기능 플래그가 꺼지면 이 Bean도 없어 세 경로가 404다. */
    @Bean
    @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    DevAiGoogleSignupController devAiGoogleSignupController(GoogleSignupService service, DevAiAuthProperties properties,
                                                            @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin) {
        return new DevAiGoogleSignupController(service, new DevAiOriginPolicy(java.util.List.of(feOrigin)),
                new DevAiRefreshCookie(properties.sameSite()));
    }

    @Bean
    @Order(1)
    SecurityFilterChain devAiAuthSecurityFilterChain(HttpSecurity http, DevAiAuthProperties properties,
                                                     DevAiIpRateLimiter limiter, DevAiIpRateLimitProperties rateLimit,
                                                     @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin) throws Exception {
        UrlBasedCorsConfigurationSource corsSource = corsSourceByCredentials(properties.allowedOrigins(),
                CREDENTIAL_PATHS, NO_CREDENTIAL_PATHS);
        // 부록 O의 세 경로: 대기 쿠키를 쓰므로 credentials를 열고, Origin은 FE Origin 하나만 허용한다. 조회만 GET이다.
        java.util.List<String> feOnly = feOrigin.isBlank() ? java.util.List.of() : java.util.List.of(feOrigin);
        registerCors(corsSource, feOnly, Set.of(DevAiGoogleSignupController.VIEW), true, "GET");
        // 공개 법률 조회는 쿠키를 쓰지 않으므로 credentials를 열지 않고, 같은 승인 Origin 목록을 쓴다(RPL-393).
        registerCors(corsSource, properties.allowedOrigins(), Set.of(DevAiLegalController.CURRENT), false, "GET");
        registerCors(corsSource, feOnly, Set.of(DevAiGoogleSignupController.CONFIRM, DevAiGoogleSignupController.DISCONNECT_ACCESS), true, "POST");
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
                DevAiGoogleController.START, bucket("google-start", rateLimit.googleStart()),
                // 가입 확인 세 경로는 시작 경로와 같은 한도를 각자의 버킷으로 쓴다(새 설정 없음).
                DevAiGoogleSignupController.VIEW, bucket("google-signup-view", rateLimit.googleStart()),
                DevAiGoogleSignupController.CONFIRM, bucket("google-signup-confirm", rateLimit.googleStart()),
                DevAiGoogleSignupController.DISCONNECT_ACCESS, bucket("google-signup-disconnect", rateLimit.googleStart()),
                // 공개 법률 조회는 시작 경로와 같은 한도를 자기 버킷으로 쓴다(새 설정 없음, RPL-393).
                DevAiLegalController.CURRENT, bucket("legal-current", rateLimit.googleStart()));
    }

    static DevAiIpRateLimitFilter.Bucket bucket(String name, DevAiIpRateLimitProperties.Limit limit) {
        return new DevAiIpRateLimitFilter.Bucket(name, limit.limit(), limit.windowSeconds());
    }

    /**
     * 설정 allowed-origins와 정확히 일치하는 Origin만 허용한다(와일드카드 없음). 메서드는 POST·OPTIONS, 요청 헤더는
     * Content-Type·Authorization만 허용한다. 응답에는 Vary: Origin이 붙는다. 승인되지 않은 Origin에는 CORS 헤더를 주지 않는다.
     * gateway-app의 DevAiCorsConfiguration(credentials=false)과는 별개다.
     * credentials는 경로 묶음별로 정한다: session 3경로만 true(계약 J.1), 나머지는 헤더 자체를 주지 않는다(RPL-450).
     */
    static UrlBasedCorsConfigurationSource corsSourceByCredentials(java.util.List<String> allowedOrigins,
                                                           Set<String> withCredentials, Set<String> withoutCredentials) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        registerCors(source, allowedOrigins, withCredentials, true, "POST");
        registerCors(source, allowedOrigins, withoutCredentials, false, "POST");
        return source;
    }

    /** 쿠키를 쓰지 않는 경로 묶음(해제 핸드오프·Consent 등)용 단일 credentials 설정. 계약 2026-12-15 CORS 형태는 credentials 없음이다. */
    static CorsConfigurationSource corsSource(java.util.List<String> allowedOrigins, Set<String> paths, boolean credentials) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        registerCors(source, allowedOrigins, paths, credentials, "POST");
        return source;
    }

    private static void registerCors(UrlBasedCorsConfigurationSource source, java.util.List<String> allowedOrigins,
                                     Set<String> paths, boolean credentials, String method) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(allowedOrigins.stream().filter(o -> !o.contains("*")).toList());
        cors.setAllowedMethods(java.util.List.of(method, "OPTIONS"));
        cors.setAllowedHeaders(java.util.List.of("Content-Type", "Authorization"));
        // 화면이 429 응답에서 다시 시도할 수 있는 시간을 읽는다.
        cors.setExposedHeaders(java.util.List.of("Retry-After"));
        cors.setAllowCredentials(credentials);
        cors.setMaxAge(600L);
        for (String path : paths) {
            source.registerCorsConfiguration(path, cors);
        }
    }
}
