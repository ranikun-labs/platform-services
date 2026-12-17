package com.ranikunlabs.platform.identity;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Selects the Identity system of record: {@code platform.identity.store = jpa | dynamodb}.
 *
 * <p>An absent value means {@code jpa}, so existing deployments keep their current wiring. Any other value
 * fails startup. Each condition is evaluated from the raw Environment, so the choice does not depend on bean
 * registration order.
 */
public final class IdentityStore {

    public static final String PROPERTY = "platform.identity.store";
    public static final String JPA = "jpa";
    public static final String DYNAMODB = "dynamodb";

    private IdentityStore() {
    }

    static String resolve(Environment environment) {
        String value = environment.getProperty(PROPERTY);
        if (value == null) {
            return JPA;
        }
        String normalized = value.trim();
        if (JPA.equals(normalized) || DYNAMODB.equals(normalized)) {
            return normalized;
        }
        throw new IllegalStateException(PROPERTY + " must be 'jpa' or 'dynamodb'");
    }

    /** Matches when the store is {@code jpa} (the default). */
    public static final class JpaCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return JPA.equals(resolve(context.getEnvironment()));
        }
    }

    /** Matches only when the store is explicitly {@code dynamodb}. */
    public static final class DynamoCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return DYNAMODB.equals(resolve(context.getEnvironment()));
        }
    }
}
