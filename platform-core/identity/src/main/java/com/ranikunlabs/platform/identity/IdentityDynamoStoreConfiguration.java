package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusPortAdapter;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;

/**
 * Wiring for {@code platform.identity.store=dynamodb} (RPL-561, RPL-559 단계 2 T-01·T-02·T-10).
 *
 * <p>Exposes the general-path ports that have a DynamoDB adapter today. The account-status read port
 * ({@link AccountStatusPort}) is bound here, backed by the account-status mirror. Registration and credential
 * ports are still NOT bound: their adapters need settings that are not decided yet (pending window, email keyer),
 * so they stay absent and the Dynamo store does not start them.
 *
 * <p>No JPA bean is created in this mode, and no DataSource either. The readiness bean fails fast in two cases:
 * the DynamoDB store is selected without its prerequisite (account-status enabled with complete settings), or a
 * relational-only composition is also switched on. Either would otherwise start silently against a store that
 * cannot serve it.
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

    /** Account-status read port for the general path. Reads go through the mirror, which is ConsistentRead. */
    @Bean
    AccountStatusPort accountStatusPort(AccountStatusMirrorPort mirror, IdentityAccountStatusProperties properties) {
        properties.requireCompleteWhenEnabled();
        return new DynamoAccountStatusPortAdapter(mirror);
    }

    /** Marker bean: the DynamoDB store prerequisites passed. */
    public record IdentityDynamoStoreReadiness() {
    }
}
