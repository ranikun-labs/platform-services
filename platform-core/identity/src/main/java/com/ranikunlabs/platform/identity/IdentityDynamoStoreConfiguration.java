package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * Wiring slot for {@code platform.identity.store=dynamodb}.
 *
 * <p>No DynamoDB system-of-record adapter is registered here yet. The login, registration, and refresh
 * adapters are still unimplemented, so no bean is created for those ports and no JPA bean is created either.
 * The readiness bean fails fast in two cases: the DynamoDB store is selected without its prerequisite
 * (account-status enabled with complete settings), or a relational-only composition is also switched on. Either
 * would otherwise start silently against a store that cannot serve it.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@EnableConfigurationProperties(IdentityAccountStatusProperties.class)
public class IdentityDynamoStoreConfiguration {

    /** Compositions that need the relational store or Redis. None of them can run with store=dynamodb. */
    static final List<String> RELATIONAL_ONLY_FLAGS = List.of(
            "platform.identity.auth.enabled",
            "platform.identity.carelog-registration.enabled",
            "platform.identity.finance-reference.enabled",
            "platform.identity.shared-signup.enabled");

    @Bean
    IdentityDynamoStoreReadiness identityDynamoStoreReadiness(
            IdentityAccountStatusProperties properties, Environment environment) {
        if (!properties.enabled()) {
            throw new IllegalStateException(
                    "platform.identity.store=dynamodb requires platform.identity.account-status.enabled=true");
        }
        properties.requireCompleteWhenEnabled();
        List<String> enabled = new ArrayList<>();
        for (String flag : RELATIONAL_ONLY_FLAGS) {
            if (environment.getProperty(flag, Boolean.class, false)) {
                enabled.add(flag);
            }
        }
        if (!enabled.isEmpty()) {
            throw new IllegalStateException(
                    "platform.identity.store=dynamodb cannot be combined with relational-only compositions: "
                            + String.join(", ", enabled) + " must be false");
        }
        return new IdentityDynamoStoreReadiness();
    }

    /** Marker bean: the DynamoDB store prerequisites passed. */
    public record IdentityDynamoStoreReadiness() {
    }
}
