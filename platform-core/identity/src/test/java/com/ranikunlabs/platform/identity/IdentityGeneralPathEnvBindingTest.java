package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-561 R2 environment-variable check. Runtime values arrive as OS environment variables, so this test feeds the
 * flag-ON settings through a {@link SystemEnvironmentPropertySource} and no {@code withPropertyValues}. It proves the
 * exact {@code PLATFORM_IDENTITY_*} names map to the dotted keys the general path reads. Relaxed binding of the typed
 * records (IdentityAccountStatusProperties) is covered by the same source.
 */
class IdentityGeneralPathEnvBindingTest {

    private static Map<String, Object> flagOnEnvironment() {
        Map<String, Object> env = new HashMap<>();
        env.put("PLATFORM_IDENTITY_STORE", "dynamodb");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED", "true");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_REGION", "ap-northeast-2");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_ACCOUNT_STATUS_TABLE", "test-account-status");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_HANDOFF_TABLE", "test-handoff");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_CLOCK_SKEW_SECONDS", "30");
        env.put("PLATFORM_IDENTITY_ACCOUNT_STATUS_ENDPOINT_OVERRIDE", "http://127.0.0.1:9");
        env.put("PLATFORM_IDENTITY_GENERAL_PATH_ENABLED", "true");
        env.put("PLATFORM_IDENTITY_DEV_AI_AUTH_IDENTITY_TABLE", "test-identity");
        env.put("PLATFORM_IDENTITY_DEV_AI_AUTH_EMAIL_KEY_SECRET_ID", "test-email-key-secret");
        env.put("PLATFORM_IDENTITY_DEV_AI_AUTH_EMAIL_KEY_ID", "k1");
        env.put("PLATFORM_IDENTITY_DEV_AI_AUTH_PENDING_WINDOW_SECONDS", "600");
        return env;
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityDynamoStoreConfiguration.class, IdentityAccountStatusConfiguration.class)
            .withBean(PasswordEncoder.class, BCryptPasswordEncoder::new);

    @Test
    void flagOnFromEnvironmentVariablesBindsEachGeneralPathPort() {
        runner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("test-env", flagOnEnvironment())))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AccountStatusPort.class);
                    assertThat(context).hasSingleBean(AccountRegistrationPort.class);
                    assertThat(context).hasSingleBean(CredentialPort.class);
                });
    }

    @Test
    void missingEmailKeyEnvVarFailsStartupClosed() {
        Map<String, Object> env = flagOnEnvironment();
        env.remove("PLATFORM_IDENTITY_DEV_AI_AUTH_EMAIL_KEY_ID");
        runner.withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("test-env", env)))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("platform.identity.dev-ai-auth.email-key-id");
                });
    }
}
