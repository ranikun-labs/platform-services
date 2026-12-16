package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.UUID;

/**
 * Starts the minimal context, runs one {@link DevAiAccessService#grant} call, and closes the context. The gate
 * in {@link DevAiGrantCommand} has already passed when this runs.
 *
 * <p>The target check runs on the environment before the context is refreshed, so no Aurora or DynamoDB connection is
 * opened against a non-DEV target. The check reads the same effective environment that the context will use.
 */
public final class SpringGrantExecutor implements GrantExecutor {

    @Override
    public GrantResult grant(UUID accountId, String operator, TrustedDevTarget target) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(org.springframework.boot.Banner.Mode.OFF)
                .listeners(new TargetVerificationListener(target))
                .properties(trustedProperties())
                .run()) {
            return context.getBean(DevAiAccessService.class).grant(accountId, operator);
        } catch (RuntimeException failure) {
            // Spring may wrap a listener failure. Surface the target mismatch itself so the command can audit it.
            Throwable cause = failure;
            while (cause != null) {
                if (cause instanceof TargetMismatchException mismatch) {
                    throw mismatch;
                }
                cause = cause.getCause();
            }
            throw failure;
        }
    }

    /**
     * The settings this CLI always passes to the context. The DynamoDB endpoint is pinned here, in the CLI only. The
     * identity module builds its client from the override, so the shared config file endpoint_url is not used
     * (PS100-R3-M01). The target check refuses any other value, including an empty one, so an env var cannot unpin it.
     */
    static String[] trustedProperties() {
        return new String[] {
                "platform.identity.account-status.enabled=true",
                "platform.identity.runtime-only=true",
                "spring.flyway.enabled=false",
                "platform.identity.account-status.endpoint-override=" + TrustedAwsEndpoints.DYNAMODB,
        };
    }

    /** Runs right after the environment is prepared and before any bean, connection, or write exists. */
    private static final class TargetVerificationListener
            implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

        private final TrustedDevTarget target;

        TargetVerificationListener(TrustedDevTarget target) {
            this.target = target;
        }

        @Override
        public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
            var environment = event.getEnvironment();
            DevAiTargetVerifier.verify(target, key -> environment.getProperty(key));
        }
    }
}
