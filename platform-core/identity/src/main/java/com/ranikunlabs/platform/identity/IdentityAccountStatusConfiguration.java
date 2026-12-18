package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusMirrorAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoIdentityHandoffAdapter;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;

/**
 * Wires the DynamoDB client, the account-status mirror, and the identity handoff beans. Off by default
 * ({@code platform.identity.account-status.enabled=false}). When off, none of these beans exist, so no
 * DynamoDB client is created and no DynamoDB call is made, including during signup.
 *
 * <p>The ledger-backed transition, dev-AI access, and reconciler beans live in
 * {@link IdentityAccountStatusJpaLedgerConfiguration} and exist only for {@code platform.identity.store=jpa}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.identity.account-status", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(IdentityAccountStatusProperties.class)
@Import({IdentityAccountStatusJpaLedgerConfiguration.class, IdentityAccountStatusDynamoLedgerConfiguration.class})
public class IdentityAccountStatusConfiguration {

    @Bean(destroyMethod = "close")
    DynamoDbClient identityDynamoDbClient(IdentityAccountStatusProperties properties) {
        properties.requireCompleteWhenEnabled();
        var builder = DynamoDbClient.builder().region(Region.of(properties.region()));
        if (properties.endpointOverride() != null && !properties.endpointOverride().isBlank()) {
            builder.endpointOverride(URI.create(properties.endpointOverride()));
        }
        return builder.build();
    }

    @Bean
    AccountStatusMirrorPort accountStatusMirrorPort(DynamoDbClient client, IdentityAccountStatusProperties properties) {
        properties.requireCompleteWhenEnabled();
        return new DynamoAccountStatusMirrorAdapter(client, properties.accountStatusTable(), Clock.systemUTC());
    }

    @Bean
    IdentityBridgeHandoffService identityBridgeHandoffService(
            AccountStatusMirrorPort mirror,
            DynamoDbClient client,
            IdentityAccountStatusProperties properties,
            Environment environment,
            // Present when the Identity Redis composition is on. When absent, both ports fail closed (DENY_ALL).
            ObjectProvider<ConsentConfirmTokenPort> consentTokens,
            ObjectProvider<ConsentConfirmTokenIssuePort> consentIssuer
    ) {
        properties.requireCompleteWhenEnabled();
        return new IdentityBridgeHandoffService(
                mirror,
                new DynamoIdentityHandoffAdapter(client, properties.handoffTable()),
                consentTokens.getIfAvailable(() -> ConsentConfirmTokenPort.DENY_ALL),
                consentIssuer.getIfAvailable(() -> ConsentConfirmTokenIssuePort.DENY_ALL),
                Clock.systemUTC(),
                properties.clockSkewSeconds(),
                new SecureRandom(),
                // Disconnect issuance is a separate switch, OFF by default (contract §10.2.b rollout rule).
                environment.getProperty("platform.identity.disconnect.enabled", Boolean.class, false));
    }
}
