package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.CorsFilter;

import java.time.Clock;
import java.util.Set;

/**
 * Dev AI 단독 구성(store=dynamodb, Dev AI JWT)에서 연결 해제 핸드오프 경로(계약 §10.2.b 2·3단계)를 연다(Draft, 기본 꺼짐).
 * 컨트롤러와 해제 Use Case({@code IdentityBridgeHandoffService})는 기존 것을 그대로 쓴다. 기존에는 컨트롤러가
 * {@code IdentityHttpConfiguration}(auth.enabled=true인 제품 Redis·JPA 스택)에만 있어서 이 구성에서는 경로가 404였다.
 *
 * <p>열리는 조건은 모두 만족할 때뿐이다: Dev AI 인증 서비스 Bean 있음(store=dynamodb + dev-ai-auth.enabled),
 * {@code platform.identity.disconnect.enabled=true}, 그리고 {@code platform.identity.auth.enabled}가 켜져 있지 않음.
 * auth.enabled=true이면 제품 스택이 같은 경로를 이미 맡으므로 이 설정은 아무것도 등록하지 않는다(중복 매핑·제품 동작 변경 없음).
 *
 * <p>인증은 동의 경로와 같은 JWT 검증을 쓰되 계정은 ACTIVE만 요구한다(저장소 장애는 503). 자격이 REVOKED이거나 회수 표식이 열린 계정도
 * 연결을 끊을 수 있어야 하므로 GRANTED·회수 표식은 보지 않는다. 계정은 토큰 sub에서만 얻는다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(DevAiAuthConfiguration.DevAiAuthServices.class)
@Conditional(DevAiDisconnectHttpConfiguration.DisconnectOnWithoutProductAuth.class)
@Import(DisconnectHandoffController.class)
public class DevAiDisconnectHttpConfiguration {

    private static final Set<String> PATHS = Set.of(DisconnectHandoffController.PATH);

    static final class DisconnectOnWithoutProductAuth extends AllNestedConditions {
        DisconnectOnWithoutProductAuth() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(name = "platform.identity.disconnect.enabled", havingValue = "true")
        static class DisconnectOn {
        }

        @ConditionalOnProperty(name = "platform.identity.auth.enabled", havingValue = "false", matchIfMissing = true)
        static class ProductAuthOff {
        }
    }

    @Bean
    @Order(3)
    SecurityFilterChain devAiDisconnectSecurityFilterChain(
            HttpSecurity http, DevAiAuthProperties properties, DevAiAuthConfiguration.DevAiAuthServices services,
            ObjectProvider<Clock> clockProvider, AccountStatusMirrorPort accountStatus,
            @org.springframework.beans.factory.annotation.Value("${PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE:}") String disconnectAudience)
            throws Exception {
        var verifier = new DevAiAccessTokenVerifier(services.signingKeys(), properties.issuer(), properties.audience(),
                clockProvider.getIfAvailable(Clock::systemUTC), properties.tokenClockSkewSeconds());
        // 재동의가 필요한 이용자의 해제 전용 Access(부록 O.5)는 이 경로에서만 받는다.
        var disconnectOnly = disconnectAudience.isBlank() ? null
                : new DevAiAccessTokenVerifier(services.signingKeys(), properties.issuer(),
                        com.ranikunlabs.platform.identity.adapter.devai.DevAiDisconnectAccessIssuer.requireAudience(disconnectAudience, properties.audience()),
                        clockProvider.getIfAvailable(Clock::systemUTC), properties.tokenClockSkewSeconds());
        http
                .securityMatcher(PATHS.toArray(String[]::new))
                .cors(cors -> cors.configurationSource(DevAiAuthHttpConfiguration.corsSource(properties.allowedOrigins(), PATHS, false)))
                .addFilterAfter(new DevAiRequestBodyLimitFilter(), CorsFilter.class)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(org.springframework.http.HttpMethod.OPTIONS).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exception -> exception.authenticationEntryPoint(
                        (request, response, failure) -> response.setStatus(HttpStatus.UNAUTHORIZED.value())))
                .addFilterBefore(DevAiConsentBearerFilter.activeAccountOnly(verifier, disconnectOnly, accountStatus),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
