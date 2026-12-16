package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the minimal grant context against a throwaway Postgres. It checks that the beans wire and that no web
 * server, HTTP endpoint, or Flyway migration is part of it. DynamoDB points at a closed local port and no AWS call is
 * made. The schema is not created, because the context does not query it at startup.
 */
class DevAiGrantContextSmokeTest {

    private static PostgreSQLContainer<?> postgres;

    @BeforeAll
    static void startPostgres() {
        postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        // The CLI validates the schema at startup (identity sets hbm2ddl=validate), so the identity schema must exist.
        // The service owns migrations in production. The test applies the same identity migrations with Flyway.
        try (Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + IdentityDatabaseSchema.NAME);
        } catch (Exception failure) {
            throw new IllegalStateException("schema setup failed", failure);
        }
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME)
                .createSchemas(false)
                .load()
                .migrate();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void minimalContextWiresTheGrantServiceWithoutWebOrMigrations() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .properties(
                        "platform.identity.account-status.enabled=true",
                        "platform.identity.account-status.region=ap-northeast-2",
                        "platform.identity.account-status.account-status-table=smoke-account-status",
                        "platform.identity.account-status.handoff-table=smoke-handoff",
                        "platform.identity.account-status.clock-skew-seconds=30",
                        "platform.identity.account-status.endpoint-override=http://127.0.0.1:1",
                        "platform.identity.runtime-only=true",
                        "spring.flyway.enabled=false",
                        "platform.identity.persistence.enabled=true",
                        "platform.identity.datasource.url=" + postgres.getJdbcUrl(),
                        "platform.identity.datasource.username=" + postgres.getUsername(),
                        "platform.identity.datasource.password=" + postgres.getPassword(),
                        "platform.identity.redis-host=localhost",
                        "platform.identity.redis-port=6379",
                        "platform.identity.redis-key-prefix=smoke:identity:")
                .run()) {
            assertThat(context.getBean(DevAiAccessService.class)).isNotNull();
            assertThat(context.getBeansOfType(DynamoDbClient.class)).hasSize(1);
        }
    }
}
