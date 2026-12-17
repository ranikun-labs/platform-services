package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Wiring slot for {@code platform.identity.store=dynamodb}.
 *
 * <p>No DynamoDB system-of-record adapter is registered here yet. The login, registration, and refresh
 * adapters are still unimplemented, so no bean is created for those ports and no JPA bean is created either.
 * This configuration only fails fast when the DynamoDB store is selected without its prerequisite
 * (account-status enabled with complete settings), so a misconfigured Lambda cannot start silently.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@EnableConfigurationProperties(IdentityAccountStatusProperties.class)
public class IdentityDynamoStoreConfiguration {

    @Bean
    IdentityDynamoStoreReadiness identityDynamoStoreReadiness(IdentityAccountStatusProperties properties) {
        if (!properties.enabled()) {
            throw new IllegalStateException(
                    "platform.identity.store=dynamodb requires platform.identity.account-status.enabled=true");
        }
        properties.requireCompleteWhenEnabled();
        return new IdentityDynamoStoreReadiness();
    }

    /** Marker bean: the DynamoDB store prerequisites passed. */
    public record IdentityDynamoStoreReadiness() {
    }
}
