package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * 원천 시험용 PostgreSQL. 기본은 Testcontainers 컨테이너다.
 *
 * <p>환경 변수 {@code RPL565_PG_URL}을 주면 그 서버를 쓴다. 이때 호스트는 {@code localhost}, {@code 127.0.0.1},
 * {@code [::1]} 중 하나여야 하고, 단일 호스트·자격 증명 없음·쿼리 없음의 형식만 받는다. 다른 형식은 접속하기 전에 거절한다.
 * 이 클래스가 만든 데이터베이스(무작위 접미사)만 닫을 때 지운다. 기존 이름의 데이터베이스는 건드리지 않는다.
 * 합성 데이터만 넣는다. 실제 운영 DB 주소는 여기에 없다.
 */
final class PostgresSourceFixture implements AutoCloseable {

    /** 로컬 서버 URL: 스킴·호스트(허용 목록)·포트·데이터베이스 이름만. 쿼리, 자격 증명, 쉼표(여러 호스트)는 없다. */
    static final Pattern LOCAL_URL = Pattern.compile(
            "^jdbc:postgresql://(localhost|127\\.0\\.0\\.1|\\[::1\\])(:\\d{1,5})?/([A-Za-z0-9_]{1,40})$");
    private static final String PROBE_PASSWORD = "probe-pass";

    private final PostgreSQLContainer<?> container;
    private final String baseUrl;
    private final String user;
    private final String password;
    private final List<String> createdDatabases = new ArrayList<>();

    PostgresSourceFixture() {
        String url = System.getenv("RPL565_PG_URL");
        if (url != null && !url.isBlank()) {
            this.container = null;
            this.baseUrl = localBaseUrl(url);
            this.user = System.getenv().getOrDefault("RPL565_PG_USER", "postgres");
            this.password = System.getenv().getOrDefault("RPL565_PG_PASSWORD", PROBE_PASSWORD);
        } else {
            this.container = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("identity_source");
            this.container.start();
            this.baseUrl = "jdbc:postgresql://" + container.getHost() + ":" + container.getMappedPort(5432) + "/";
            this.user = container.getUsername();
            this.password = container.getPassword();
        }
    }

    /**
     * 허용된 로컬 URL을 "스킴://호스트:포트/"로 정규화한다. 허용 형식이 아니면 접속 전에 예외다. 예외 메시지에는 입력 값을 넣지 않는다.
     */
    static String localBaseUrl(String url) {
        Matcher m = LOCAL_URL.matcher(url.trim());
        if (!m.matches()) {
            throw new IllegalStateException("RPL565_PG_URL은 localhost·127.0.0.1·[::1]의 단일 호스트 URL만 허용한다(접속하지 않는다)");
        }
        String port = m.group(2) == null ? "" : m.group(2);
        return "jdbc:postgresql://" + m.group(1) + port + "/";
    }

    /** 무작위 접미사를 붙인 새 데이터베이스를 만들고 그 이름을 돌려준다. 이 객체가 만든 이름만 닫을 때 지운다. */
    String createDatabase(String prefix) throws SQLException {
        String name = prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try (Connection admin = admin("postgres"); Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + name);
        }
        createdDatabases.add(name);
        return name;
    }

    String user() {
        return user;
    }

    String password() {
        return password;
    }

    /** 데이터베이스 이름을 붙인 접속 URL(자격 증명 없음). */
    String url(String database) {
        return baseUrl + database;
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

    /** 이 객체가 만든 데이터베이스만 지운다. 컨테이너 모드는 컨테이너를 멈춘다. */
    @Override
    public void close() throws SQLException {
        try {
            for (String name : createdDatabases) {
                try (Connection admin = admin("postgres"); Statement statement = admin.createStatement()) {
                    statement.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
                }
            }
        } finally {
            createdDatabases.clear();
            if (container != null) {
                container.stop();
            }
        }
    }
}
