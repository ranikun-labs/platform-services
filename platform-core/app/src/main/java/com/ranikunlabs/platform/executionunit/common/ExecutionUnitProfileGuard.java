package com.ranikunlabs.platform.executionunit.common;

import java.util.Arrays;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Refuses to start when more than one runtime profile is active: {@code lambda}, {@code lambda-shared-ai},
 * and {@code lambda-reclaim} are mutually exclusive.
 *
 * <p>Registered through META-INF/spring.factories and running last ({@link Ordered#LOWEST_PRECEDENCE}), so it sees
 * profiles from additional profiles and from config files. It does nothing for a single profile or for no profile,
 * which keeps the existing {@code lambda} and ECS paths unchanged.
 */
public final class ExecutionUnitProfileGuard implements EnvironmentPostProcessor, Ordered {

    public static final String LAMBDA = "lambda";
    public static final String SHARED_AI = "lambda-shared-ai";
    public static final String RECLAIM = "lambda-reclaim";
    public static final String DOCUMENT_HUB = "lambda-document-hub";

    private static final List<String> MUTUALLY_EXCLUSIVE = List.of(LAMBDA, SHARED_AI, RECLAIM, DOCUMENT_HUB);

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> active = Arrays.stream(environment.getActiveProfiles())
                .filter(MUTUALLY_EXCLUSIVE::contains)
                .toList();
        if (active.size() > 1) {
            throw new IllegalStateException(
                    "Mutually exclusive runtime profiles are active together: " + active
                            + ". Activate exactly one of " + MUTUALLY_EXCLUSIVE + ".");
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
