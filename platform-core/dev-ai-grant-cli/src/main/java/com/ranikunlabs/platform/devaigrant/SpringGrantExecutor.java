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

    /** Autoconfiguration that builds the Aurora DataSource, JPA, and Flyway. DynamoDB mode excludes it. */
    static final String DYNAMODB_EXCLUDED_AUTOCONFIG = String.join(",",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration",
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration");

    @Override
    public GrantResult grant(UUID accountId, String operator, TrustedDevTarget target, StoreMode mode) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(org.springframework.boot.Banner.Mode.OFF)
                .listeners(new TargetVerificationListener(target, mode))
                .properties(trustedProperties(mode))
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
        return trustedProperties(StoreMode.JPA);
    }

    /** JPA mode keeps the original settings. DynamoDB mode selects the DynamoDB ledger and excludes the Aurora beans. */
    static String[] trustedProperties(StoreMode mode) {
        java.util.List<String> properties = new java.util.ArrayList<>(java.util.List.of(
                "platform.identity.account-status.enabled=true",
                "platform.identity.runtime-only=true",
                "spring.flyway.enabled=false",
                "platform.identity.account-status.endpoint-override=" + TrustedAwsEndpoints.DYNAMODB,
                "platform.identity.store=" + mode.value()));
        if (mode == StoreMode.DYNAMODB) {
            properties.add("spring.autoconfigure.exclude=" + DYNAMODB_EXCLUDED_AUTOCONFIG);
            properties.add("platform.identity.dev-ai-grant.dynamodb-ledger=true");
        }
        return properties.toArray(String[]::new);
    }

    /** Runs right after the environment is prepared and before any bean, connection, or write exists. */
    private static final class TargetVerificationListener
            implements ApplicationListener<ApplicationEnvironmentPreparedEvent> {

        private final TrustedDevTarget target;
        private final StoreMode mode;

        TargetVerificationListener(TrustedDevTarget target, StoreMode mode) {
            this.target = target;
            this.mode = mode;
        }

        @Override
        public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
            var environment = event.getEnvironment();
            DevAiTargetVerifier.verify(target, key -> environment.getProperty(key), mode);
        }
    }
}
