package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * 원천 시험용 PostgreSQL. 기본은 Testcontainers 컨테이너다. 시험 전용 속성 환경 변수 {@code RPL565_PG_URL}(접속 URL)과
 * {@code RPL565_PG_USER}, {@code RPL565_PG_PASSWORD}를 주면 그 서버를 쓴다(로컬 일회용 서버, 합성 데이터만).
 * 실제 운영 DB 주소는 여기에 없다.
 */
final class PostgresSourceFixture implements AutoCloseable {

    private static final String PROBE_PASSWORD = "probe-pass";

    private final PostgreSQLContainer<?> container;
    private final String externalUrl;
    private final String user;
    private final String password;

    PostgresSourceFixture() {
        String url = System.getenv("RPL565_PG_URL");
        if (url != null && !url.isBlank()) {
            this.container = null;
            this.externalUrl = url;
            this.user = System.getenv().getOrDefault("RPL565_PG_USER", "postgres");
            this.password = System.getenv().getOrDefault("RPL565_PG_PASSWORD", PROBE_PASSWORD);
        } else {
            this.container = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("identity_source");
            this.container.start();
            this.externalUrl = null;
            this.user = container.getUsername();
            this.password = container.getPassword();
        }
    }

    String password() {
        return password;
    }

    /** 데이터베이스 이름을 붙인 접속 URL(자격 증명 없음). */
    String url(String database) {
        if (externalUrl != null) {
            return externalUrl.replaceFirst("/[^/?]*(\\?|$)", "/" + database + "$1");
        }
        return "jdbc:postgresql://" + container.getHost() + ":" + container.getMappedPort(5432) + "/" + database;
    }

    JdbcSourceConfiguration config(String database, String applicationName) {
        String url = url(database) + (applicationName == null ? "" : "?ApplicationName=" + applicationName);
        return new JdbcSourceConfiguration("probe-source", ReconciliationModel.SourceKind.TARGET_IDENTITY, url, user,
                password.toCharArray());
    }

    JdbcSourceConfiguration config(String database) {
        return config(database, null);
    }

    SourceInspectionProfile profile() {
        return SourceInspectionProfile.canonicalTarget();
    }

    Connection admin(String database) throws SQLException {
        return DriverManager.getConnection(url(database), user, password);
    }

    void createDatabase(String name) throws SQLException {
        try (Connection admin = admin("postgres"); Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + name);
            statement.execute("CREATE DATABASE " + name);
        }
    }

    /** 식별 스키마 Migration을 target까지 적용한다(null이면 끝까지). */
    void migrate(String database, String targetVersion) {
        Flyway.configure().dataSource(url(database), user, password).schemas("identity")
                .locations("classpath:db/migration")
                .target(targetVersion == null ? MigrationVersion.LATEST : MigrationVersion.fromVersion(targetVersion))
                .load().migrate();
    }

    /** 합성 스냅샷을 그대로 넣는다. 시간은 epoch 마이크로초 문자열로 넣어 정밀도를 잃지 않는다. */
    void seed(String database, Snapshot snapshot) throws SQLException {
        try (Connection c = admin(database)) {
            c.setAutoCommit(false);
            for (AccountRow a : snapshot.accounts()) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO identity.platform_accounts "
                        + "(id, status, primary_email, created_at, updated_at, version, dev_ai_access) VALUES "
                        + "(?, ?, ?, " + MICROS + ", " + MICROS + ", ?, ?)")) {
                    p.setObject(1, a.id());
                    p.setString(2, a.status());
                    p.setString(3, a.primaryEmail());
                    p.setString(4, String.valueOf(a.createdAtMicros()));
                    p.setString(5, String.valueOf(a.updatedAtMicros()));
                    p.setLong(6, a.version());
                    p.setString(7, a.devAiAccess());
                    p.executeUpdate();
                }
            }
            for (CredentialRow cr : snapshot.credentials()) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO identity.password_credentials "
                        + "(account_id, login_id, password_hash, created_at, updated_at, credential_revision) VALUES "
                        + "(?, ?, ?, " + MICROS + ", " + MICROS + ", ?)")) {
                    p.setObject(1, cr.accountId());
                    p.setString(2, cr.loginId());
                    p.setString(3, cr.passwordHash());
                    p.setString(4, "0");
                    p.setString(5, "0");
                    p.setLong(6, cr.credentialRevision());
                    p.executeUpdate();
                }
            }
            for (ExternalRow e : snapshot.externals()) {
                try (PreparedStatement p = c.prepareStatement("INSERT INTO identity.external_identities "
                        + "(account_id, provider, provider_subject, created_at, updated_at) VALUES "
                        + "(?, ?, ?, " + MICROS + ", " + MICROS + ")")) {
                    p.setObject(1, e.accountId());
                    p.setString(2, e.provider());
                    p.setString(3, e.providerSubject());
                    p.setString(4, String.valueOf(e.createdAtMicros()));
                    p.setString(5, String.valueOf(e.createdAtMicros()));
                    p.executeUpdate();
                }
            }
            c.commit();
        }
    }

    static final String MICROS = "(TIMESTAMPTZ 'epoch' + (? || ' microseconds')::interval)";

    @Override
    public void close() {
        if (container != null) {
            container.stop();
        }
    }
}
