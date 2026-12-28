package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.IdentityRuntimeProperties;
import com.ranikunlabs.platform.identity.TestPostgres;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-548: 런타임 계정과 migration 계정이 같은 비-superuser 계정일 때 {@link IdentityRuntimeSchemaPrivileges}
 * 의 마지막 REVOKE 가 그 계정 자신의 이력 표 권한을 회수하는지 고정한다.
 *
 * <p>이 시험은 현재 동작을 고정한다(characterization). 같은 계정이면 다음 Flyway 검증이 실패하므로, 운영에서는
 * 런타임과 migration 계정을 분리하거나 Flyway CLI 로 적용해야 한다. 이 시험은 코드 수정을 요구하지 않는다.
 */
class IdentityV4V6SameRolePrivilegeTest {

    private final String role = "identity_same_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final String password = "identity_same_role_test_password";
    private TestPostgres postgres;

    @BeforeEach
    void startPostgres() throws SQLException {
        postgres = TestPostgres.start();
        try (Connection admin = admin(); Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER PASSWORD '" + password + "'");
            statement.execute("CREATE SCHEMA " + IdentityDatabaseSchema.NAME + " AUTHORIZATION " + role);
        }
    }

    @AfterEach
    void stopPostgres() {
        if (postgres != null) {
            postgres.close();
        }
    }

    @Test
    void sameRoleReconcileRevokesItsOwnHistoryReadAndNextValidateFails() throws Exception {
        IdentityRuntimeProperties properties = new IdentityRuntimeProperties(
                new IdentityRuntimeProperties.Datasource(postgres.jdbcUrl(), role, password),
                new IdentityRuntimeProperties.FlywayDatasource(postgres.jdbcUrl(), role, password),
                "localhost",
                6379,
                "identity:",
                false);

        IdentityPersistenceConfiguration configuration = new IdentityPersistenceConfiguration();
        var flywayConfiguration = Flyway.configure();
        configuration.identityFlywayLocation(properties, new MockEnvironment()
                .withProperty("platform.metrics.environment", "test")).customize(flywayConfiguration);
        Flyway flyway = flywayConfiguration.load();

        // 첫 실행: V1~V6 적용 뒤 reconcile 이 같은 계정의 이력 표 권한을 회수한다.
        configuration.identityFlywayMigrationStrategy(properties).migrate(flyway);

        try (Connection admin = admin(); Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT has_table_privilege('" + role + "', 'identity.flyway_schema_history', 'SELECT')")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getBoolean(1)).isFalse();
        }

        try (Connection sameRole = DriverManager.getConnection(postgres.jdbcUrl(), role, password);
             Statement statement = sameRole.createStatement()) {
            assertThatThrownBy(() -> statement.executeQuery(
                    "SELECT count(*) FROM " + IdentityDatabaseSchema.NAME + ".flyway_schema_history"))
                    .isInstanceOfSatisfying(SQLException.class,
                            error -> assertThat(error.getSQLState()).isEqualTo("42501"));
        }

        // 다음 검증(기동 시 validate)은 같은 이력 표를 읽어야 하므로 실패한다.
        assertThatThrownBy(flyway::validate)
                .isInstanceOf(FlywayException.class)
                .satisfies(error -> {
                    Throwable root = error;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).isInstanceOfSatisfying(SQLException.class,
                            sql -> assertThat(sql.getSQLState()).isEqualTo("42501"));
                });
    }

    private Connection admin() throws SQLException {
        return DriverManager.getConnection(postgres.jdbcUrl(), postgres.username(), postgres.password());
    }
}
