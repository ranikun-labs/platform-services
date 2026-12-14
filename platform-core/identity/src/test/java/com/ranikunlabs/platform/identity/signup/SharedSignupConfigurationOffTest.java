package com.ranikunlabs.platform.identity.signup;

import com.ranikunlabs.platform.identity.SharedSignupConfiguration;
import com.ranikunlabs.platform.identity.application.signup.OwnerBindingHasher;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** The feature is OFF by default: no bean exists and nothing can run (contract §3.11.8). */
class SharedSignupConfigurationOffTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SharedSignupConfiguration.class);

    @Test
    void withoutTheFlagNoSignupBeanExists() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SharedSignupService.class);
            assertThat(context).doesNotHaveBean(OwnerBindingHasher.class);
        });
    }

    @Test
    void anExplicitFalseKeepsItOffEvenWhenSecretsArePresent() {
        runner.withPropertyValues(
                        "platform.identity.shared-signup.enabled=false",
                        "platform.identity.shared-signup.owner-hmac-key=test-only-dummy-owner-hmac-key-000000",
                        "platform.identity.shared-signup.beta-service-secret=test-only-dummy-beta-service-secret-0000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(SharedSignupService.class);
                });
    }

    @Test
    void enablingWithoutTheOwnerKeyFailsStartupAndDoesNotEchoSecrets() {
        runner.withPropertyValues(
                        "platform.identity.shared-signup.enabled=true",
                        "platform.identity.shared-signup.beta-service-secret=test-only-dummy-beta-service-secret-0000",
                        "platform.identity.shared-signup.expiry-safety-seconds=30")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessages(context.getStartupFailure()))
                            .doesNotContain("test-only-dummy-beta-service-secret-0000");
                });
    }

    private static String rootMessages(Throwable failure) {
        StringBuilder all = new StringBuilder();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            all.append(current.getMessage()).append('\n');
        }
        return all.toString();
    }
}
