package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

class IdentityStoreSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SelectionProbe.class);

    @Test
    void absentStoreSelectsJpaSoExistingDeploymentsKeepTheirWiring() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasBean("jpaSelected");
            assertThat(context).doesNotHaveBean("dynamoSelected");
        });
    }

    @Test
    void explicitJpaSelectsJpa() {
        runner.withPropertyValues("platform.identity.store=jpa").run(context -> {
            assertThat(context).hasBean("jpaSelected");
            assertThat(context).doesNotHaveBean("dynamoSelected");
        });
    }

    @Test
    void explicitDynamodbSelectsOnlyTheDynamoBranch() {
        runner.withPropertyValues("platform.identity.store=dynamodb").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean("jpaSelected");
            assertThat(context).hasBean("dynamoSelected");
        });
    }

    @Test
    void unknownStoreValueFailsStartupInsteadOfFallingBack() {
        runner.withPropertyValues("platform.identity.store=mongo").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("platform.identity.store");
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class SelectionProbe {

        @org.springframework.context.annotation.Bean
        @Conditional(IdentityStore.JpaCondition.class)
        String jpaSelected() {
            return "jpa";
        }

        @org.springframework.context.annotation.Bean
        @Conditional(IdentityStore.DynamoCondition.class)
        String dynamoSelected() {
            return "dynamodb";
        }
    }
}
