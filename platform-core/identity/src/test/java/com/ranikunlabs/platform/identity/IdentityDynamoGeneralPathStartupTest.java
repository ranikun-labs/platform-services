package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusPortAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialCheckpointPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.PasswordCredentialUpdatePort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientReader;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoTokenSessionAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * General-path port wiring (RPL-561 R1). Runner-level only: no DataSource or JPA auto-configuration runs here, so
 * "no DataSource" is proven by the app-module lambda profile test, not by this file. No AWS calls: the endpoint is a
 * closed local address and the Dev AI key is fetched lazily, never at startup.
 */
class IdentityDynamoGeneralPathStartupTest {

    private static final String[] VALID_DYNAMO = {
            "platform.identity.store=dynamodb",
            "platform.identity.account-status.enabled=true",
            "platform.identity.account-status.region=ap-northeast-2",
            "platform.identity.account-status.account-status-table=test-account-status",
            "platform.identity.account-status.handoff-table=test-handoff",
            "platform.identity.account-status.clock-skew-seconds=30",
            "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
    };

    private static final String[] GENERAL_PATH_KEYS = {
            "platform.identity.dev-ai-auth.identity-table=test-identity",
            "platform.identity.dev-ai-auth.email-key-secret-id=test-email-key-secret",
            "platform.identity.dev-ai-auth.email-key-id=k1",
            "platform.identity.dev-ai-auth.pending-window-seconds=600"
    };

    private static final String GENERAL_PATH_ON = "platform.identity.general-path.enabled=true";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityDynamoStoreConfiguration.class, IdentityAccountStatusConfiguration.class)
            .withBean(PasswordEncoder.class, BCryptPasswordEncoder::new);

    private static String[] concat(String[]... parts) {
        return java.util.Arrays.stream(parts).flatMap(java.util.Arrays::stream).toArray(String[]::new);
    }

    @Test
    void flagOffLeavesTheGeneralPathPortsUnbound() {
        runner.withPropertyValues(VALID_DYNAMO).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AccountStatusPort.class);
            assertThat(context).doesNotHaveBean(AccountRegistrationPort.class);
            assertThat(context).doesNotHaveBean(CredentialPort.class);
            assertThat(context).doesNotHaveBean(TokenSessionPort.class);
            assertThat(context).doesNotHaveBean(CredentialCheckpointPort.class);
            assertThat(context).doesNotHaveBean(PasswordCredentialUpdatePort.class);
            assertThat(context).doesNotHaveBean(ProductClientReader.class);
        });
    }

    @Test
    void flagOnBindsEachGeneralPathPortOnce() {
        runner.withPropertyValues(concat(VALID_DYNAMO, GENERAL_PATH_KEYS, new String[] {GENERAL_PATH_ON})).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AccountStatusPort.class);
            assertThat(context).hasSingleBean(AccountRegistrationPort.class);
            assertThat(context).hasSingleBean(CredentialPort.class);
            assertThat(context).hasSingleBean(TokenSessionPort.class);
            assertThat(context).hasSingleBean(CredentialCheckpointPort.class);
            assertThat(context).hasSingleBean(PasswordCredentialUpdatePort.class);
            assertThat(context).hasSingleBean(ProductClientReader.class);
            assertThat(context.getBean(TokenSessionPort.class)).isInstanceOf(DynamoTokenSessionAdapter.class);
            assertThat(context.getBean(AccountStatusPort.class)).isInstanceOf(DynamoAccountStatusPortAdapter.class);
            assertThat(context.getBean(AccountRegistrationPort.class)).isInstanceOf(DynamoAccountRegistrationAdapter.class);
            assertThat(context.getBean(CredentialPort.class)).isInstanceOf(DynamoCredentialAdapter.class);
        });
    }

    @Test
    void blockServiceUsesTheDynamoSessionPortWhenGeneralPathAndLedgerAreOn() {
        runner.withPropertyValues(concat(VALID_DYNAMO, GENERAL_PATH_KEYS,
                new String[] {GENERAL_PATH_ON, "platform.identity.dev-ai-grant.dynamodb-ledger=true"})).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService.class);
        });
    }

    @Test
    void blockServiceIsAbsentWhenGeneralPathIsOff() {
        runner.withPropertyValues(concat(VALID_DYNAMO, GENERAL_PATH_KEYS,
                new String[] {"platform.identity.dev-ai-grant.dynamodb-ledger=true"})).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService.class);
        });
    }

    @Test
    void flagOnFailsWhenTheDevAiEmailKeyIsMissing() {
        String[] withoutKey = java.util.Arrays.stream(GENERAL_PATH_KEYS)
                .filter(line -> !line.startsWith("platform.identity.dev-ai-auth.email-key-secret-id"))
                .toArray(String[]::new);
        runner.withPropertyValues(concat(VALID_DYNAMO, withoutKey, new String[] {GENERAL_PATH_ON})).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("email-key-secret-id");
        });
    }

    @Test
    void flagOnFailsWhenNeitherPendingWindowSettingIsSet() {
        String[] withoutPending = java.util.Arrays.stream(GENERAL_PATH_KEYS)
                .filter(line -> !line.startsWith("platform.identity.dev-ai-auth.pending-window-seconds"))
                .toArray(String[]::new);
        runner.withPropertyValues(concat(VALID_DYNAMO, withoutPending, new String[] {GENERAL_PATH_ON})).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("pending-window-seconds");
        });
    }

    @Test
    void generalPathOverrideWinsOverTheDevAiPendingWindow() {
        runner.withPropertyValues(concat(VALID_DYNAMO, GENERAL_PATH_KEYS,
                        new String[] {GENERAL_PATH_ON, "platform.identity.registration.pending-window-seconds=120"}))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(IdentityDynamoStoreConfiguration.pendingWindowSeconds(context.getEnvironment()))
                            .isEqualTo(120L);
                });
    }
}
