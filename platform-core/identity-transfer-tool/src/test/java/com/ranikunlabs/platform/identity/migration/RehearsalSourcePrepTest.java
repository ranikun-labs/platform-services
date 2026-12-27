package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 준비용 합성 원천의 가드 거절 시험. 거절은 접속·쓰기 전에 일어나야 한다(각 거절 규칙마다 하나). */
class RehearsalSourcePrepTest {

    @Test
    void operatingEnvironmentIsRefusedBeforeAnyConnection() {
        assertThatThrownBy(() -> RehearsalSourcePrep.assertSourceAllowed("op",
                "jdbc:postgresql://127.0.0.1:5432/" + RehearsalSourcePrep.SOURCE_DB))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("stg 환경에서만");
    }

    @Test
    void nonLocalHostIsRefused() {
        assertThatThrownBy(() -> RehearsalSourcePrep.assertSourceAllowed("stg",
                "jdbc:postgresql://db.example.test:5432/" + RehearsalSourcePrep.SOURCE_DB))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("localhost");
    }

    @Test
    void credentialsOrQueryInTheUrlAreRefused() {
        assertThatThrownBy(() -> RehearsalSourcePrep.assertSourceAllowed("stg",
                "jdbc:postgresql://127.0.0.1:5432/" + RehearsalSourcePrep.SOURCE_DB + "?user=x"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("localhost");
    }

    @Test
    void anotherDatabaseNameIsRefused() {
        assertThatThrownBy(() -> RehearsalSourcePrep.assertSourceAllowed("stg", "jdbc:postgresql://127.0.0.1:5432/postgres"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("고정 이름");
    }

    @Test
    void theFixedLocalSourceIsAllowed() {
        RehearsalSourcePrep.assertSourceAllowed("stg", "jdbc:postgresql://127.0.0.1:5432/" + RehearsalSourcePrep.SOURCE_DB);
        RehearsalSourcePrep.assertSourceAllowed("stg", "jdbc:postgresql://localhost/" + RehearsalSourcePrep.SOURCE_DB);
    }

    @Test
    void copyRowsAreRefusedForAnyTableNameThatIsNotStaging(@TempDir Path dir) {
        // 가드가 DynamoDB 호출 전에 거절하므로 클라이언트는 null이어도 된다.
        assertThatThrownBy(() -> RehearsalSourcePrep.writeCopyRows(null, "dev-platform-account-status", dir.resolve("k.tsv"), RehearsalSourcePrep.synthetic()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("스테이징 이름 형식");
        assertThatThrownBy(() -> RehearsalSourcePrep.writeCopyRows(null, "dev-identity-stg-1-identity", dir.resolve("k.tsv"), RehearsalSourcePrep.synthetic()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("스테이징 이름 형식");
    }

    /** 빈 DB가 아니면 쓰지 않는다. 고정 이름의 DB를 만들고 미리 마이그레이션해 둔 뒤 거절을 확인한다. */
    @Test
    void seedRefusesADatabaseThatAlreadyHasTheIdentitySchema() throws Exception {
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try (java.sql.Connection admin = pg.admin("postgres"); Statement s = admin.createStatement()) {
                s.execute("CREATE DATABASE " + RehearsalSourcePrep.SOURCE_DB);
            }
            try {
                pg.migrate(RehearsalSourcePrep.SOURCE_DB, null);
                assertThatThrownBy(() -> RehearsalSourcePrep.seedSource(pg, "stg", RehearsalSourcePrep.SOURCE_DB))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("빈 DB만");
                assertThat(RehearsalSourcePrep.countAccounts(pg, RehearsalSourcePrep.SOURCE_DB)).isZero();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    static void dropSourceDatabase(PostgresSourceFixture pg) throws java.sql.SQLException {
        try (java.sql.Connection admin = pg.admin("postgres"); Statement s = admin.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + RehearsalSourcePrep.SOURCE_DB);
        }
    }
}
