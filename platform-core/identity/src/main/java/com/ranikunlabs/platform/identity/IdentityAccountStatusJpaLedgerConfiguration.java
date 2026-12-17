package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Ledger-backed account-status services (transition, dev-AI access, reconciler). They depend on the JPA
 * {@link AccountStatusLedgerPort} and {@link TokenSessionPort}, so they exist only when
 * {@code platform.identity.store=jpa} and account-status is enabled. The DynamoDB store does not create them.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.identity.account-status", name = "enabled", havingValue = "true")
@Conditional(IdentityStore.JpaCondition.class)
@EnableConfigurationProperties(IdentityAccountStatusProperties.class)
public class IdentityAccountStatusJpaLedgerConfiguration {

    @Bean
    AccountStatusTransitionService accountStatusTransitionService(
            // Mirror first: resolving it validates the DynamoDB account-status settings before the ledger is required.
            AccountStatusMirrorPort mirror,
            AccountStatusLedgerPort ledger,
            TokenSessionPort tokenSessions,
            IdentityAccountStatusProperties properties
    ) {
        properties.requireCompleteWhenEnabled();
        return new AccountStatusTransitionService(
                ledger, mirror, tokenSessions, Clock.systemUTC(), properties.clockSkewSeconds());
    }

    @Bean
    DevAiAccessService devAiAccessService(
            AccountStatusMirrorPort mirror,
            AccountStatusLedgerPort ledger,
            IdentityAccountStatusProperties properties
    ) {
        properties.requireCompleteWhenEnabled();
        return new DevAiAccessService(
                ledger, mirror, Clock.systemUTC(), properties.clockSkewSeconds(), new Slf4jDevAiAuditAdapter());
    }

    @Bean
    AccountStatusReconciler accountStatusReconciler(
            AccountStatusMirrorPort mirror,
            AccountStatusLedgerPort ledger,
            AccountStatusTransitionService transitions,
            DevAiAccessService devAi
    ) {
        return new AccountStatusReconciler(ledger, mirror, transitions, devAi);
    }
}
