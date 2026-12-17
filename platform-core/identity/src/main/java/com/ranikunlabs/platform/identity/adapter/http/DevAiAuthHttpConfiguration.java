package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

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
            DevAiAuthController.LOGIN, DevAiAuthController.REFRESH, DevAiAuthController.LOGOUT);

    @Bean
    DevAiAuthController devAiAuthController(DevAiAuthConfiguration.DevAiAuthServices services, DevAiAuthProperties properties) {
        return new DevAiAuthController(services.signup(), services.verification(), services.session(),
                new DevAiOriginPolicy(properties.allowedOrigins()), new DevAiRefreshCookie(properties.sameSite()));
    }

    @Bean
    @Order(1)
    SecurityFilterChain devAiAuthSecurityFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher(request -> HttpMethod.POST.matches(request.getMethod()) && PATHS.contains(request.getServletPath()))
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
        return http.build();
    }
}
