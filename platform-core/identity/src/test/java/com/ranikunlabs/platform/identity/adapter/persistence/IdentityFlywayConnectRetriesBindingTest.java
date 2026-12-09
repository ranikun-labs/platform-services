package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.IdentityRuntimeProperties;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the DEV Flyway-only connection path still receives spring.flyway.connect-retries: the Identity
 * customizer replaces the DataSource but runs after Spring Boot applied the Flyway properties. No Docker or
 * database connection is needed because Flyway is configured but never migrated.
 */
class IdentityFlywayConnectRetriesBindingTest {
    private static final String MIGRATOR_URL = "jdbc:postgresql://migrator.invalid/platform";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(FlywayAutoConfiguration.class))
            .withBean(javax.sql.DataSource.class,
                    () -> new DriverManagerDataSource("jdbc:postgresql://runtime.invalid/platform", "app", "pw"))
            .withBean(FlywayMigrationStrategy.class, () -> flyway -> { })
            .withBean(FlywayConfigurationCustomizer.class, () -> new IdentityPersistenceConfiguration()
                    .identityFlywayLocation(
                            new IdentityRuntimeProperties(
                                    new IdentityRuntimeProperties.Datasource(
                                            "jdbc:postgresql://runtime.invalid/platform", "app", "pw"),
                                    new IdentityRuntimeProperties.FlywayDatasource(MIGRATOR_URL, "owner", "pw"),
                                    "localhost", 6379, "identity:", false),
                            new MockEnvironment().withProperty("platform.metrics.environment", "dev")));

    @Test
    void environmentVariableConnectRetriesReachFlywayAfterTheIdentityCustomizerReplacesTheDataSource() {
        runner.withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(
                        new SystemEnvironmentPropertySource("env", Map.of("SPRING_FLYWAY_CONNECT_RETRIES", "5"))))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var configuration = context.getBean(Flyway.class).getConfiguration();
                    assertThat(configuration.getConnectRetries()).isEqualTo(5);
                    assertThat(configuration.getConnectRetriesInterval()).isEqualTo(120);
                    // The customizer's own migrator DataSource is the one that carries the retries.
                    assertThat(configuration.getDataSource())
                            .isInstanceOf(org.flywaydb.core.internal.jdbc.DriverDataSource.class);
                    assertThat(((org.flywaydb.core.internal.jdbc.DriverDataSource) configuration.getDataSource()).getUrl())
                            .isEqualTo(MIGRATOR_URL);
                });
    }

    @Test
    void withoutTheVariableFlywayKeepsItsDefaultOfNoRetries() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(Flyway.class).getConfiguration().getConnectRetries()).isZero();
        });
    }
}
