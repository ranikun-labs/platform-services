package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.IdentityAccountStatusConfiguration;
import com.ranikunlabs.platform.identity.IdentityAccountStatusProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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
    void enabledWithoutClockSkewBindsContractDefaultTenSeconds() {
        new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnly.class)
                .withPropertyValues(
                        "platform.identity.account-status.enabled=true",
                        "platform.identity.account-status.region=ap-northeast-2",
                        "platform.identity.account-status.account-status-table=test-account-status",
                        "platform.identity.account-status.handoff-table=test-handoff")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(IdentityAccountStatusProperties.class).clockSkewSeconds()).isEqualTo(10L);
                });
    }

    @Test
    void clockSkewAboveContractMaximumFailsStartup() {
        runner.withPropertyValues(
                "platform.identity.account-status.enabled=true",
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff",
                "platform.identity.account-status.clock-skew-seconds=31")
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

    @Test
    void nullClockSkewDefaultsToTenAndRangeIsTenToThirtyInclusive() {
        assertThat(new IdentityAccountStatusProperties(true, "ap-northeast-2", "a", "b", null, null).clockSkewSeconds())
                .isEqualTo(IdentityAccountStatusProperties.DEFAULT_CLOCK_SKEW_SECONDS)
                .isEqualTo(10L);
        for (long outside : new long[] {-1, 0, 9, 31}) {
            assertThatThrownBy(() -> new IdentityAccountStatusProperties(true, "r", "a", "h", outside, null).requireCompleteWhenEnabled())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("clock-skew-seconds");
        }
        for (long inside : new long[] {10, 30}) {
            new IdentityAccountStatusProperties(true, "r", "a", "h", inside, null).requireCompleteWhenEnabled();
        }
    }

    @EnableConfigurationProperties(IdentityAccountStatusProperties.class)
    static class PropertiesOnly {
    }
}
