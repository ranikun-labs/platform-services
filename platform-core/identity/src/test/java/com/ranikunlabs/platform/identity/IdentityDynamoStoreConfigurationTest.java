package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

class IdentityDynamoStoreConfigurationTest {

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
            // The Dynamo store now binds AccountStatusPort, which needs the account-status mirror from the
            // account-status composition. Without it the port bean cannot be created.
            .withUserConfiguration(IdentityDynamoStoreConfiguration.class, IdentityAccountStatusConfiguration.class)
                    .withBean(PasswordEncoder.class, BCryptPasswordEncoder::new);

    @Test
    void startsWhenOnlyTheDynamoPrerequisitesAreSet() {
        runner.withPropertyValues(VALID_DYNAMO).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness.class);
        });
    }

    @Test
    void failsWhenAccountStatusIsDisabled() {
        runner.withPropertyValues("platform.identity.store=dynamodb").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("account-status.enabled=true");
        });
    }

    @Test
    void failsAndNamesEachRelationalOnlyCompositionThatIsSwitchedOn() {
        for (String flag : IdentityDynamoStoreConfiguration.RELATIONAL_ONLY_FLAGS) {
            runner.withPropertyValues(VALID_DYNAMO)
                    .withPropertyValues(flag + "=true")
                    .run(context -> {
                        assertThat(context).as(flag).hasFailed();
                        assertThat(context.getStartupFailure()).as(flag)
                                .hasStackTraceContaining("cannot be combined with relational-only compositions")
                                .hasStackTraceContaining(flag);
                    });
        }
    }

    @Test
    void relationalFlagsSetToFalseDoNotBlockStartup() {
        runner.withPropertyValues(VALID_DYNAMO)
                .withPropertyValues(
                        "platform.identity.auth.enabled=false",
                        "platform.identity.shared-signup.enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
