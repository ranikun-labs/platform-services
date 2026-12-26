package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.DevAiIpRateLimitProperties;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRevokePendingAdapter;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.CorsFilter;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Map;
import java.util.Set;

/**
 * store=dynamodb에서 동의 확인 경로(G4 발급·G2 확정)를 연결한다(Draft, 기본 꺼짐). 두 컨트롤러는 기존에 auth.enabled(Redis·JPA)
 * 설정으로만 등록돼 dynamodb 모드에서는 Bearer 인증도 컨트롤러도 없었다. 켜지는 조건은 Dev AI 인증 서비스 Bean이 있고
 * {@code platform.identity.dev-ai.consent-confirm.enabled=true}일 때뿐이다.
 *
 * <p>보안 체인(Order 2)은 동의 두 경로와 연결 확인 두 경로(부록 M.7.4)만 맡는다: CORS(허용 Origin 정확 일치), Dev AI JWT 검증 + 계정 ACTIVE·GRANTED·회수 표식 재확인
 * ({@link DevAiConsentBearerFilter}), 나머지 전부 인증 필요. 기존 auth.enabled 체인과 Gateway 블랙리스트는 건드리지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(DevAiAuthConfiguration.DevAiAuthServices.class)
@ConditionalOnProperty(name = "platform.identity.dev-ai.consent-confirm.enabled", havingValue = "true")
@Import({DevAiConsentConfirmController.class, DevAiConsentTokenController.class, DevAiConnectCodeController.class})
public class DevAiConsentHttpConfiguration {

    private static final Set<String> PATHS = Set.of(DevAiConsentTokenController.PATH, DevAiConsentConfirmController.PATH,
            DevAiConnectCodeController.REQUEST, DevAiConnectCodeController.CONFIRM);

    /**
     * auth.enabled(Redis·JPA 제품 Bearer)와 함께 켜면 동의 경로의 인증 방식이 바뀐다(제품 Bearer는 401, client 표가 비면 400). 두 기능을
     * 함께 쓰는 것을 허용할지는 Owner 결정이 없으므로 기동 단계에서 거부한다(fail-closed).
     */
    @Bean
    DevAiConsentExclusivity devAiConsentExclusivity(org.springframework.core.env.Environment environment) {
        if (environment.getProperty("platform.identity.auth.enabled", Boolean.class, false)) {
            throw new IllegalStateException("platform.identity.dev-ai.consent-confirm.enabled with platform.identity.dev-ai-auth.enabled "
                    + "cannot be combined with platform.identity.auth.enabled=true (the consent routes would change authentication); "
                    + "turn one side off");
        }
        return new DevAiConsentExclusivity();
    }

    /** 동의 경로가 제품 Bearer 체인과 겹치지 않음을 확인했다는 표지 Bean. */
    record DevAiConsentExclusivity() {
    }

    @Bean
    DevAiAccessTokenVerifier devAiConsentTokenVerifier(
            DevAiAuthProperties properties, DevAiAuthConfiguration.DevAiAuthServices services, ObjectProvider<Clock> clockProvider) {
        return new DevAiAccessTokenVerifier(services.signingKeys(), properties.issuer(), properties.audience(),
                clockProvider.getIfAvailable(Clock::systemUTC), properties.tokenClockSkewSeconds());
    }

    @Bean
    RevokePendingPort devAiRevokePending(DevAiAuthProperties properties, DynamoDbClient dynamo) {
        return new DynamoRevokePendingAdapter(dynamo, properties.identityTable());
    }

    @Bean
    @Order(2)
    SecurityFilterChain devAiConsentSecurityFilterChain(
            HttpSecurity http, DevAiAuthProperties properties, DevAiAccessTokenVerifier verifier,
            AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending,
            DevAiIpRateLimiter limiter, DevAiIpRateLimitProperties rateLimit) throws Exception {
        http
                .securityMatcher(PATHS.toArray(String[]::new))
                .cors(cors -> cors.configurationSource(DevAiAuthHttpConfiguration.corsSource(properties.allowedOrigins(), PATHS, false)))
                .addFilterAfter(new DevAiRequestBodyLimitFilter(), CorsFilter.class)
                .addFilterAfter(new DevAiIpRateLimitFilter(Map.of(
                        DevAiConsentTokenController.PATH, DevAiAuthHttpConfiguration.bucket("consent", rateLimit.consent()),
                        DevAiConsentConfirmController.PATH, DevAiAuthHttpConfiguration.bucket("consent", rateLimit.consent()),
                        // 연결 확인은 동의와 같은 한도를 각자의 버킷으로 쓴다(새 설정 없음).
                        DevAiConnectCodeController.REQUEST, DevAiAuthHttpConfiguration.bucket("connect-code-request", rateLimit.consent()),
                        DevAiConnectCodeController.CONFIRM, DevAiAuthHttpConfiguration.bucket("connect-code-confirm", rateLimit.consent())),
                        Set.of(), limiter, rateLimit.requireClientIp()), CorsFilter.class)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(org.springframework.http.HttpMethod.OPTIONS).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(exception -> exception.authenticationEntryPoint(
                        (request, response, failure) -> response.setStatus(HttpStatus.UNAUTHORIZED.value())))
                .addFilterBefore(new DevAiConsentBearerFilter(verifier, accountStatus, revokePending),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
