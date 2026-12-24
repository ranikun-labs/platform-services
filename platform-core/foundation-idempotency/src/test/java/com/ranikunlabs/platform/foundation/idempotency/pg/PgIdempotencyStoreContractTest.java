package com.ranikunlabs.platform.foundation.idempotency.pg;

import com.ranikunlabs.platform.foundation.idempotency.IdempotencyStore;
import com.ranikunlabs.platform.foundation.idempotency.testkit.IdempotencyContractSuite;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * PostgreSQL 16 실제 엔진(Testcontainers)으로 TCK를 돌린다. Docker가 없으면 컨테이너 시작에서 실패한다(건너뛰지 않는다).
 */
@Tag("real-engine")
class PgIdempotencyStoreContractTest extends IdempotencyContractSuite {

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    @BeforeAll
    static void createSchema() throws Exception {
        POSTGRES.start();
        try (Connection connection = openAdmin(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS idempotency_resources (id text PRIMARY KEY)");
            statement.execute("CREATE TABLE IF NOT EXISTS idempotency_records ("
                    + " guard_key text PRIMARY KEY,"
                    + " fingerprint text NOT NULL,"
                    + " resource_id text NOT NULL REFERENCES idempotency_resources(id))");
        }
    }

    @Override
    protected Subject newSubject() {
        try (Connection connection = openAdmin(); Statement statement = connection.createStatement()) {
            // 테스트마다 빈 상태에서 시작한다(같은 컨테이너를 공유하므로 TRUNCATE로 격리한다).
            statement.execute("TRUNCATE idempotency_records, idempotency_resources");
        } catch (Exception failure) {
            throw new IllegalStateException("could not reset PostgreSQL tables", failure);
        }
        PgIdempotencyStore store = new PgIdempotencyStore(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        return new Subject() {
            @Override
            public IdempotencyStore store() {
                return store;
            }

            @Override
            public void seedResource(String resourceId) {
                execute("INSERT INTO idempotency_resources(id) VALUES ('" + resourceId + "')");
            }

            @Override
            public boolean resourceExists(String resourceId) {
                return scalar("SELECT count(*) FROM idempotency_resources WHERE id = '" + resourceId + "'") == 1;
            }

            @Override
            public long resourceCount() {
                return scalar("SELECT count(*) FROM idempotency_resources");
            }
        };
    }

    private static Connection openAdmin() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void execute(String sql) {
        try (Connection connection = openAdmin(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static long scalar(String sql) {
        try (Connection connection = openAdmin(); Statement statement = connection.createStatement();
             var rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
