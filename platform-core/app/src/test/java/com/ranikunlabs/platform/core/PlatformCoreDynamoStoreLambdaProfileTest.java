package com.ranikunlabs.platform.core;

import com.ranikunlabs.platform.identity.IdentityRuntimeProperties;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the full Platform Core context with the {@code lambda} profile (store=dynamodb). The context must start
 * with no DataSource, no JPA EntityManagerFactory, and no ledger-backed account-status services. The DynamoDB
 * mirror is created lazily, so no endpoint is called. The override points at a closed local port.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff",
                "platform.identity.account-status.clock-skew-seconds=30",
                "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
        })
@ActiveProfiles("lambda")
class PlatformCoreDynamoStoreLambdaProfileTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithoutDataSourceOrJpaAndWiresTheDynamoStoreBeans() {
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        assertThat(context.getBeansOfType(EntityManagerFactory.class)).isEmpty();
        assertThat(context.getBeansOfType(IdentityRuntimeProperties.class)).isEmpty();
        assertThat(context.getBeansOfType(AccountStatusTransitionService.class)).isEmpty();

        assertThat(context.getBeansOfType(IdentityDynamoStoreReadiness.class)).hasSize(1);
        assertThat(context.getBeansOfType(AccountStatusMirrorPort.class)).hasSize(1);
        assertThat(context.getBeansOfType(IdentityBridgeHandoffService.class)).hasSize(1);
    }
}
