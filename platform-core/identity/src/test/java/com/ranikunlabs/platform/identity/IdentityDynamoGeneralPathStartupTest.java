package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusPortAdapter;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-01 기동 시험과 T-10 콜드 기동 시험. store=dynamodb 일반 경로는 DataSource 없이 기동하고 계정 상태 포트만 노출한다.
 * 이 시험은 로컬 모의 구성만 쓴다. AWS 호출은 없다(endpoint-override는 존재하지 않는 로컬 주소).
 */
class IdentityDynamoGeneralPathStartupTest {

    private static final String[] VALID_DYNAMO = {
            "platform.identity.store=dynamodb",
            "platform.identity.account-status.enabled=true",
            "platform.identity.account-status.region=ap-northeast-2",
            "platform.identity.account-status.account-status-table=test-account-status",
            "platform.identity.account-status.handoff-table=test-handoff",
            "platform.identity.account-status.clock-skew-seconds=30",
            "platform.identity.account-status.endpoint-override=http://127.0.0.1:9",
            "platform.identity.dev-ai-auth.identity-table=test-identity",
            "platform.identity.dev-ai-auth.email-key-secret-id=test-email-key-secret",
            "platform.identity.dev-ai-auth.email-key-id=k1",
            "platform.identity.dev-ai-auth.pending-window-seconds=600"
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityDynamoStoreConfiguration.class,
                    IdentityAccountStatusConfiguration.class)
                    .withBean(PasswordEncoder.class, BCryptPasswordEncoder::new);

    @Test
    void coldStartWithDynamoStoreNeedsNoDataSourceAndBindsTheAccountStatusPort() {
        runner.withPropertyValues(VALID_DYNAMO).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(DataSource.class);
            assertThat(context).hasSingleBean(AccountStatusPort.class);
            assertThat(context.getBean(AccountStatusPort.class)).isInstanceOf(DynamoAccountStatusPortAdapter.class);
        });
    }

    @Test
    void dynamoStoreDoesNotCreateTheRelationalLedgerBeans() {
        runner.withPropertyValues(VALID_DYNAMO).run(context -> {
            assertThat(context).doesNotHaveBean("accountStatusTransitionService");
            assertThat(context).doesNotHaveBean("accountStatusReconciler");
            assertThat(context).doesNotHaveBean("devAiAccessService");
        });
    }

    @Test
    void registrationAndCredentialPortsAreBoundForTheDynamoStore() {
        runner.withPropertyValues(VALID_DYNAMO).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AccountRegistrationPort.class);
            assertThat(context).hasSingleBean(CredentialPort.class);
            assertThat(context.getBean(AccountRegistrationPort.class))
                    .isInstanceOf(DynamoAccountRegistrationAdapter.class);
            assertThat(context.getBean(CredentialPort.class)).isInstanceOf(DynamoCredentialAdapter.class);
        });
    }

    @Test
    void generalPathOverrideWinsOverTheDevAiPendingWindow() {
        runner.withPropertyValues(VALID_DYNAMO)
                .withPropertyValues("platform.identity.registration.pending-window-seconds=120")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(IdentityDynamoStoreConfiguration.pendingWindowSeconds(context.getEnvironment()))
                            .isEqualTo(120L);
                });
    }

    @Test
    void startupFailsWhenNeitherPendingWindowSettingIsSet() {
        java.util.List<String> withoutPending = java.util.Arrays.stream(VALID_DYNAMO)
                .filter(line -> !line.startsWith("platform.identity.dev-ai-auth.pending-window-seconds"))
                .toList();
        runner.withPropertyValues(withoutPending.toArray(String[]::new)).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("pending-window-seconds");
        });
    }
}

