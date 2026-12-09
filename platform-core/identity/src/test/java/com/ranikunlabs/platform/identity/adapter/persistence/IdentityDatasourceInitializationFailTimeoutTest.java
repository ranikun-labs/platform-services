package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.IdentityRuntimeProperties;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IdentityDatasourceInitializationFailTimeoutTest {
    private static final String URL = "jdbc:postgresql://runtime.invalid/platform";

    private static IdentityRuntimeProperties properties(IdentityRuntimeProperties.Datasource datasource) {
        return new IdentityRuntimeProperties(datasource, null, "localhost", 6379, "identity:", false);
    }

    private static InstrumentedHikariDataSource build(IdentityRuntimeProperties.Datasource datasource) {
        return (InstrumentedHikariDataSource) new IdentityPersistenceConfiguration().dataSource(properties(datasource));
    }

    @Test
    void unsetKeepsHikariDefault() {
        long hikariDefault = new HikariConfig().getInitializationFailTimeout();
        try (InstrumentedHikariDataSource dataSource =
                     build(new IdentityRuntimeProperties.Datasource(URL, "app", "pw"))) {
            assertThat(hikariDefault).isEqualTo(1L);
            assertThat(dataSource.getInitializationFailTimeout()).isEqualTo(hikariDefault);
        }
    }

    @Test
    void explicitValueIsAppliedToHikari() {
        try (InstrumentedHikariDataSource dataSource = build(
                new IdentityRuntimeProperties.Datasource(URL, "app", "pw", Duration.ofSeconds(60)))) {
            assertThat(dataSource.getInitializationFailTimeout()).isEqualTo(60_000L);
        }
    }

    @Test
    void environmentVariableBindsAsMilliseconds() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("env", Map.of(
                "PLATFORM_IDENTITY_DATASOURCE_URL", URL,
                "PLATFORM_IDENTITY_DATASOURCE_USERNAME", "app",
                "PLATFORM_IDENTITY_DATASOURCE_PASSWORD", "pw",
                "PLATFORM_IDENTITY_DATASOURCE_INITIALIZATION_FAIL_TIMEOUT", "60000")));
        IdentityRuntimeProperties.Datasource bound = new Binder(ConfigurationPropertySources.get(environment))
                .bind("platform.identity.datasource", IdentityRuntimeProperties.Datasource.class).get();
        assertThat(bound.initializationFailTimeout()).isEqualTo(Duration.ofMillis(60_000));
    }

    @Test
    void absentEnvironmentVariableBindsNull() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("map", Map.of(
                "platform.identity.datasource.url", URL,
                "platform.identity.datasource.username", "app",
                "platform.identity.datasource.password", "pw")));
        IdentityRuntimeProperties.Datasource bound = new Binder(ConfigurationPropertySources.get(environment))
                .bind("platform.identity.datasource", IdentityRuntimeProperties.Datasource.class).get();
        assertThat(bound.initializationFailTimeout()).isNull();
    }
}
