package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceAuthConfiguration;
import com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceAuthController;
import com.ranikunlabs.platform.identity.adapter.token.FinanceReferenceJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.adapter.token.FinanceReferenceJwtProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.util.Set;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "platform.identity.finance-reference.enabled", havingValue = "true")
@EnableConfigurationProperties({FinanceReferenceProperties.class, FinanceReferenceJwtProperties.class})
@Import({
        FinanceReferenceAuthController.class,
        FinanceReferenceAuthConfiguration.class,
        FinanceReferenceStoreConfiguration.class,
        FinanceReferenceSignupHttpConfiguration.class
})
public class FinanceReferenceIdentityConfiguration {

    @Bean
    Set<UUID> financeReferenceSelectedAccountIds(
            FinanceReferenceProperties feature,
            FinanceReferenceJwtProperties jwt,
            Environment environment
    ) {
        return FinanceReferenceConfigurationGuard.validate(feature, jwt, signupEnabled(environment), environment);
    }

    /**
     * Owns its Clock inline instead of exposing a Clock bean, so the Carelog identityAuthClock stays the
     * only Clock bean regardless of which compositions load. The token issuer only needs epoch time.
     */
    @Bean
    FinanceReferenceJwtAccessTokenIssuer financeReferenceJwtAccessTokenIssuer(
            FinanceReferenceJwtProperties properties
    ) {
        return new FinanceReferenceJwtAccessTokenIssuer(properties, Clock.systemUTC());
    }

    /** Same property that gates FinanceReferenceSignupHttpConfiguration, so the two cannot disagree. */
    static boolean signupEnabled(Environment environment) {
        return environment.getProperty("platform.identity.finance-reference.signup.enabled", Boolean.class, false);
    }
}
