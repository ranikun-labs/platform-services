package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.IdentityAccountStatusConfiguration;
import com.ranikunlabs.platform.identity.IdentityAccountStatusProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdentityAccountStatusConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityAccountStatusConfiguration.class);

    @Test
    void disabledByDefaultCreatesNoDynamoDbClientOrHandoffBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(DynamoDbClient.class)).isEmpty();
            assertThat(context.getBeanNamesForType(com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService.class))
                    .isEmpty();
        });
    }

    @Test
    void enabledWithoutClockSkewFailsStartupBecauseItHasNoDefault() {
        runner.withPropertyValues(
                "platform.identity.account-status.enabled=true",
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("clock-skew-seconds");
                });
    }

    @Test
    void enabledWithoutTableNameFailsStartup() {
        runner.withPropertyValues(
                "platform.identity.account-status.enabled=true",
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.clock-skew-seconds=30")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void validationAcceptsDisabledWithoutAnyValueAndRejectsNegativeSkew() {
        new IdentityAccountStatusProperties(false, null, null, null, null, null).requireCompleteWhenEnabled();

        assertThatThrownBy(() -> new IdentityAccountStatusProperties(
                true, "ap-northeast-2", "a", "b", -1L, null).requireCompleteWhenEnabled())
                .isInstanceOf(IllegalStateException.class);
    }

    /** 회수 시각에 더하는 여유는 O-2(10초)보다 짧을 수 없다. */
    @Test
    void clockSkewBelowTenSecondsRefusesStartup() {
        for (long tooShort : new long[] {-1, 0, 9}) {
            assertThatThrownBy(() -> new IdentityAccountStatusProperties(true, "r", "a", "h", tooShort, null).requireCompleteWhenEnabled())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("clock-skew-seconds");
        }
        for (long enough : new long[] {10, 30}) {
            new IdentityAccountStatusProperties(true, "r", "a", "h", enough, null).requireCompleteWhenEnabled();
        }
    }
}
