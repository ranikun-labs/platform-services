package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-548: V3 까지 적용된 DB 에 V4~V6 을 적용한 뒤, 새 열(version, dev_ai_access)을 모르는 옛 Core 의
 * INSERT·상태 UPDATE 가 그대로 동작하고 기존 행이 유지되는지 확인한다.
 */
class IdentityV4V6OldCoreCompatibilityTest {

    private TestPostgres postgres;

    @BeforeEach
    void startPostgres() throws SQLException {
        postgres = TestPostgres.start();
        try (Connection admin = admin(); Statement statement = admin.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS " + IdentityDatabaseSchema.NAME);
        }
    }

    @AfterEach
    void stopPostgres() {
        if (postgres != null) {
            postgres.close();
        }
    }

    @Test
    void oldCoreWritesKeepWorkingAfterV4ToV6AndExistingRowsSurvive() throws Exception {
        assertThat(flyway("3").migrate().migrationsExecuted).isEqualTo(3);

        UUID activeId = UUID.randomUUID();
        UUID inactiveId = UUID.randomUUID();
        try (Connection connection = connection()) {
            // V3 까지의 옛 Core 가 쓰던 형태: 새 열 없이 INSERT
            oldCoreInsert(connection, activeId, "ACTIVE");
            oldCoreInsert(connection, inactiveId, "INACTIVE");
        }

        Flyway current = flyway(null);
        assertThat(current.migrate().migrationsExecuted).isEqualTo(3);
        current.validate();

        try (Connection connection = connection()) {
            // 기존 행: 상태 유지, 새 열은 기본값(version 0, dev_ai_access NULL = 미부여)
            assertThat(statusOf(connection, activeId)).isEqualTo("ACTIVE");
            assertThat(statusOf(connection, inactiveId)).isEqualTo("INACTIVE");
            assertThat(versionOf(connection, activeId)).isZero();
            assertThat(devAiAccessOf(connection, activeId)).isNull();

            // 옛 Core 의 INSERT 가 V6 이후에도 성공하고 새 열은 기본값으로 채워진다
            UUID newId = UUID.randomUUID();
            oldCoreInsert(connection, newId, "ACTIVE");
            assertThat(versionOf(connection, newId)).isZero();
            assertThat(devAiAccessOf(connection, newId)).isNull();

            // 옛 Core 의 상태 UPDATE(version 을 모르고 status 만 변경)가 1행 갱신된다
            assertThat(oldCoreUpdateStatus(connection, activeId, "INACTIVE")).isEqualTo(1);
            assertThat(statusOf(connection, activeId)).isEqualTo("INACTIVE");
            assertThat(oldCoreUpdateStatus(connection, inactiveId, "ACTIVE")).isEqualTo(1);
            assertThat(statusOf(connection, inactiveId)).isEqualTo("ACTIVE");

            assertThat(countAccounts(connection)).isEqualTo(3);
        }

        assertThat(successfulVersions()).containsExactly("1", "2", "3", "4", "5", "6");
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure()
                .dataSource(postgres.jdbcUrl(), postgres.username(), postgres.password())
                .locations("classpath:db/migration")
                .schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME)
                .createSchemas(false);
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private Connection admin() throws SQLException {
        return DriverManager.getConnection(postgres.jdbcUrl(), postgres.username(), postgres.password());
    }

    private Connection connection() throws SQLException {
        return admin();
    }

    private static void oldCoreInsert(Connection connection, UUID id, String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO identity.platform_accounts (id, status, primary_email, created_at, updated_at) "
                        + "VALUES (?, ?, NULL, now(), now())")) {
            statement.setObject(1, id);
            statement.setString(2, status);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static int oldCoreUpdateStatus(Connection connection, UUID id, String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE identity.platform_accounts SET status = ?, updated_at = now() WHERE id = ?")) {
            statement.setString(1, status);
            statement.setObject(2, id);
            return statement.executeUpdate();
        }
    }

    private static String statusOf(Connection connection, UUID id) throws SQLException {
        return singleString(connection, "SELECT status FROM identity.platform_accounts WHERE id = ?", id);
    }

    private static String devAiAccessOf(Connection connection, UUID id) throws SQLException {
        return singleString(connection, "SELECT dev_ai_access FROM identity.platform_accounts WHERE id = ?", id);
    }

    private static long versionOf(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version FROM identity.platform_accounts WHERE id = ?")) {
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getLong(1);
            }
        }
    }

    private static String singleString(Connection connection, String sql, UUID id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, id);
            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getString(1);
            }
        }
    }

    private static int countAccounts(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT count(*) FROM identity.platform_accounts")) {
            assertThat(result.next()).isTrue();
            return result.getInt(1);
        }
    }

    private List<String> successfulVersions() throws SQLException {
        List<String> versions = new ArrayList<>();
        try (Connection connection = connection();
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT version FROM identity.flyway_schema_history WHERE success ORDER BY installed_rank")) {
            while (result.next()) {
                versions.add(result.getString(1));
            }
        }
        return versions;
    }
}
