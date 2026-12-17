package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link IdentityRuntimeProperties} (datasource, Flyway, Redis) only for {@code platform.identity.store=jpa}.
 * The DynamoDB store has no DataSource, so its datasource and Redis values are not required and are not bound.
 * With the jpa default the binding and its validation are unchanged.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.JpaCondition.class)
@EnableConfigurationProperties(IdentityRuntimeProperties.class)
public class IdentityRuntimePropertiesRegistration {
}
