package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.IdentityAccountStatusConfiguration;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Docker-free context check for the grant CLI wiring. {@code DevAiGrantApplication} imports
 * {@link IdentityAccountStatusConfiguration} and reads {@link DevAiAccessService} from the context. The JPA ledger
 * and token-session ports are stubbed here, so no DataSource or database is needed. In jpa mode the ledger-backed
 * services must come from that import. In dynamodb mode they must be absent.
 */
class DevAiGrantWiringTest {

    private static final String ACCOUNT_STATUS_ON = "platform.identity.account-status.enabled=true";
    private static final String[] ACCOUNT_STATUS = {
            ACCOUNT_STATUS_ON,
            "platform.identity.account-status.region=ap-northeast-2",
            "platform.identity.account-status.account-status-table=test-account-status",
            "platform.identity.account-status.handoff-table=test-handoff",
            "platform.identity.account-status.clock-skew-seconds=30",
            "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityAccountStatusConfiguration.class, LedgerStubs.class);

    @Test
    void jpaDefaultProvidesTheDevAiGrantServiceTheCliReads() {
        runner.withPropertyValues(ACCOUNT_STATUS).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DevAiAccessService.class);
            assertThat(context).hasSingleBean(AccountStatusTransitionService.class);
            assertThat(context).hasSingleBean(AccountStatusReconciler.class);
        });
    }

    @Test
    void dynamodbStoreDoesNotCreateTheLedgerBackedServices() {
        runner.withPropertyValues(ACCOUNT_STATUS)
                .withPropertyValues("platform.identity.store=dynamodb")
                .run(context -> assertThat(context).doesNotHaveBean(DevAiAccessService.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class LedgerStubs {
        @Bean
        AccountStatusLedgerPort accountStatusLedgerPort() {
            return mock(AccountStatusLedgerPort.class);
        }

        @Bean
        TokenSessionPort tokenSessionPort() {
            return mock(TokenSessionPort.class);
        }
    }
}
