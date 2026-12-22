package com.ranikunlabs.platform.executionunit.common;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.ImportSelector;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotationMetadata;

/**
 * Refuses to start an execution-unit configuration class unless its own runtime profile is active. Without that
 * profile the unit would start with the wrong settings, for example with Redis and DataSource auto-configuration on.
 *
 * <p>The check is an {@link ImportSelector}, so it runs before auto-configuration is evaluated and its message is the
 * one that surfaces. It affects only the classes that carry this annotation. {@link ExecutionUnitProfileGuard}
 * covers several runtime profiles active together.
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import(RequiresRuntimeProfile.Check.class)
public @interface RequiresRuntimeProfile {

    String value();

    /** Imports nothing. It only validates the active profiles. */
    final class Check implements ImportSelector {

        private final Environment environment;

        Check(Environment environment) {
            this.environment = environment;
        }

        @Override
        public String[] selectImports(AnnotationMetadata unit) {
            String required = unit.getAnnotations().get(RequiresRuntimeProfile.class).getString("value");
            String[] active = environment.getActiveProfiles();
            if (!Arrays.asList(active).contains(required)) {
                String className = unit.getClassName();
                throw new IllegalStateException(className.substring(className.lastIndexOf('.') + 1)
                        + " requires the active profile '" + required + "' but the active profiles are "
                        + Arrays.toString(active) + ".");
            }
            return new String[0];
        }
    }
}
