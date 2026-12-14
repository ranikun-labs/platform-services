package com.ranikunlabs.platform.identity;

import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * Test database for the shared signup integration tests. By default it starts a Testcontainers Postgres like the
 * other Identity integration tests. When {@code IDENTITY_TEST_POSTGRES_URL} (a JDBC URL to a server, not to one
 * database), {@code IDENTITY_TEST_POSTGRES_USER}, and {@code IDENTITY_TEST_POSTGRES_PASSWORD} are set, it creates
 * a fresh database on that server instead. That path exists only for machines without Docker.
 */
public final class TestPostgres implements AutoCloseable {

    private final PostgreSQLContainer<?> container;
    private final String jdbcUrl;
    private final String username;
    private final String password;

    private TestPostgres(PostgreSQLContainer<?> container, String jdbcUrl, String username, String password) {
        this.container = container;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    public static TestPostgres start() {
        String serverUrl = System.getenv("IDENTITY_TEST_POSTGRES_URL");
        if (serverUrl == null || serverUrl.isBlank()) {
            PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:16-alpine");
            container.start();
            return new TestPostgres(container, container.getJdbcUrl(), container.getUsername(), container.getPassword());
        }
        String user = System.getenv().getOrDefault("IDENTITY_TEST_POSTGRES_USER", "postgres");
        String password = System.getenv().getOrDefault("IDENTITY_TEST_POSTGRES_PASSWORD", "");
        String database = "identity_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(serverUrl, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not create the test database", failure);
        }
        int slash = serverUrl.lastIndexOf('/');
        String url = serverUrl.substring(0, slash + 1) + database;
        return new TestPostgres(null, url, user, password);
    }

    public String jdbcUrl() {
        return jdbcUrl;
    }

    public String username() {
        return username;
    }

    public String password() {
        return password;
    }

    @Override
    public void close() {
        if (container != null) {
            container.stop();
        }
    }
}
