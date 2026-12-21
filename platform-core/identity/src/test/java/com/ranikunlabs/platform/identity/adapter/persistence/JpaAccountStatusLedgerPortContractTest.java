package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.contract.AccountStatusLedgerPortContractTest;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.util.UUID;

/**
 * JPA 원장({@link JpaAccountStatusLedgerAdapter}) 공용 계약 시험. PostgreSQL은 Testcontainers로 띄운다.
 * Docker가 없으면 컨테이너 시작에서 실패한다. 다른 DB로 우회하지 않는다.
 */
@SpringBootTest(
        classes = JpaAccountStatusLedgerPortContractTest.TestApplication.class,
        webEnvironment = WebEnvironment.NONE,
        properties = {
                "spring.flyway.enabled=false",
                "spring.jpa.hibernate.ddl-auto=validate",
                "platform.identity.persistence.enabled=true",
                "platform.identity.redis-host=localhost",
                "platform.identity.redis-port=6379",
                "platform.identity.redis-key-prefix=test:identity:"
        }
)
class JpaAccountStatusLedgerPortContractTest extends AccountStatusLedgerPortContractTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    @Autowired
    private JpaAccountStatusLedgerAdapter adapter;

    @Autowired
    private DataSource dataSource;

    @BeforeAll
    static void migrateSchema() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME)
                .createSchemas(true)
                .load()
                .migrate();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("platform.identity.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("platform.identity.datasource.username", POSTGRES::getUsername);
        registry.add("platform.identity.datasource.password", POSTGRES::getPassword);
    }

    @Override
    protected AccountStatusLedgerPort createPort() {
        return adapter;
    }

    @Override
    protected void seedAccount(UUID accountId, AccountStatus status, long version, String devAiAccessOrNull) {
        new JdbcTemplate(dataSource).update(
                "INSERT INTO identity.platform_accounts (id, status, version, dev_ai_access, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, now(), now())",
                accountId, status.name(), version, devAiAccessOrNull);
    }

    @Override
    protected Snapshot readBack(UUID accountId) {
        return new JdbcTemplate(dataSource).query(
                        "SELECT status, version, dev_ai_access FROM identity.platform_accounts WHERE id = ?",
                        (rs, row) -> new Snapshot(
                                AccountStatus.valueOf(rs.getString("status")),
                                rs.getLong("version"),
                                rs.getString("dev_ai_access")),
                        accountId)
                .stream().findFirst().orElse(null);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(IdentityPersistenceConfiguration.class)
    static class TestApplication {
    }
}
