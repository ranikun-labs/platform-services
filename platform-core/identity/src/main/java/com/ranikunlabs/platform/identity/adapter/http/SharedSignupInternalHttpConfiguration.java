package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.SharedSignupProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.util.Arrays;
import java.util.List;

/**
 * Internal-only HTTP surface for shared signup. Imported by the shared signup composition, so none of these beans
 * exist while the feature is OFF. The security chain owns {@code /api/v1/internal/**} completely: only the Beta
 * service credential reaches the three shared signup endpoints, and every other internal path is denied.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSecurity
@Import(SharedSignupInternalController.class)
public class SharedSignupInternalHttpConfiguration {

    static final String INTERNAL_PATTERN = "/api/v1/internal/**";

    @Bean
    BetaServiceCredentialVerifier betaServiceCredentialVerifier(SharedSignupProperties properties, Environment environment) {
        List<String> others = Arrays.asList(
                environment.getProperty("platform.identity.product-claims.service-secret"),
                environment.getProperty("gateway.internal-secret"));
        return new BetaServiceCredentialVerifier(properties.getBetaServiceSecret(), others);
    }

    @Bean
    BetaServiceAuthenticationFilter betaServiceAuthenticationFilter(BetaServiceCredentialVerifier verifier) {
        return new BetaServiceAuthenticationFilter(verifier);
    }

    /** The filter belongs to the internal security chain only; it must not also run as a servlet filter. */
    @Bean
    FilterRegistrationBean<BetaServiceAuthenticationFilter> betaServiceAuthenticationFilterRegistration(
            BetaServiceAuthenticationFilter filter
    ) {
        FilterRegistrationBean<BetaServiceAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain sharedSignupInternalSecurityFilterChain(
            HttpSecurity http,
            BetaServiceAuthenticationFilter authenticationFilter
    ) throws Exception {
        http
                .securityMatcher(INTERNAL_PATTERN)
                // Service-to-service JSON calls. No cookies, no browser session, so there is no ambient credential.
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST,
                                SharedSignupInternalController.RESERVE_PATH,
                                SharedSignupInternalController.REISSUE_PATH,
                                SharedSignupInternalController.STATE_PATH)
                        .hasAuthority(BetaServiceCredentialVerifier.AUTHORITY)
                        .anyRequest().denyAll())
                .addFilterBefore(authenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
