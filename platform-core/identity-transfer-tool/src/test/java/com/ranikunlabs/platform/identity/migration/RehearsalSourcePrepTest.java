package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Refused;
import com.ranikunlabs.platform.identity.migration.RehearsalSourceGuard.Endpoint;
import java.sql.Connection;
import java.sql.Statement;
import org.junit.jupiter.api.Test;

/**
 * 준비용 원천 서버 확인과 원천 만들기 시험(계약 3.14). 접속 전 거절과 서버 표시 거절을 나눠 본다.
 * 원천 DB 이름은 고정 이름이고, 시험이 만들고 끝에 지운다. 도구는 DB를 만들거나 지우지 않는다.
 */
class RehearsalSourcePrepTest {

    private static final String SOURCE_DB = RehearsalSourceGuard.SOURCE_DB;

    @Test
    void endpointRefusesAnotherDatabaseNameBeforeAnyConnection() {
        assertThatThrownBy(() -> RehearsalSourceGuard.endpoint("jdbc:postgresql://db.example.test:5432/postgres", "u", "p"))
                .isInstanceOf(Refused.class).hasMessageContaining("고정 이름");
        assertThatThrownBy(() -> RehearsalSourceGuard.endpoint("jdbc:postgresql://db.example.test:5432/", "u", "p"))
                .isInstanceOf(Refused.class).hasMessageContaining("형식");
    }

    @Test
    void endpointRefusesEmptyValuesAndCredentialBearingUrls() {
        assertThatThrownBy(() -> RehearsalSourceGuard.endpoint("jdbc:postgresql://h:5432/" + SOURCE_DB, "", "p"))
                .isInstanceOf(Refused.class).hasMessageContaining("없다");
        assertThatThrownBy(() -> RehearsalSourceGuard.endpoint("jdbc:postgresql://h:5432/" + SOURCE_DB + "?user=x", "u", "p"))
                .isInstanceOf(Refused.class).hasMessageContaining("허용 형식");
    }

    @Test
    void endpointDoesNotPrintItsValues() {
        Endpoint e = RehearsalSourceGuard.endpoint("jdbc:postgresql://db.example.test:5432/" + SOURCE_DB, "sentinel-user",
                "SENTINEL-PASS");
        assertThat(e.toString()).doesNotContain("sentinel").doesNotContain("db.example.test");
    }

    @Test
    void anUnreachableServerIsRefusedNotVerified() {
        Endpoint e = RehearsalSourceGuard.endpoint("jdbc:postgresql://127.0.0.1:1/" + SOURCE_DB, "u", "p");
        assertThatThrownBy(() -> RehearsalSourceGuard.verifyServer(e, false))
                .isInstanceOf(Refused.class).hasMessageContaining("확인하지 못했다");
    }

    @Test
    void auroraAndRdsMarkersRefuseAndNothingIsWritten() throws Exception {
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceDb(pg);
            try {
                Endpoint e = endpointOf(pg);
                try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement()) {
                    s.execute("CREATE FUNCTION public.aurora_version() RETURNS integer LANGUAGE sql AS 'SELECT 1'");
                }
                assertThatThrownBy(() -> RehearsalSourcePrep.createSynthetic(e))
                        .isInstanceOf(Refused.class).hasMessageContaining("Aurora 표시");
                assertThat(schemaExists(pg)).isFalse();
                try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement()) {
                    s.execute("DROP FUNCTION public.aurora_version()");
                    s.execute("ALTER DATABASE " + SOURCE_DB + " SET rds.logical_replication = 'on'");
                }
                assertThatThrownBy(() -> RehearsalSourceGuard.verifyServer(e, false))
                        .isInstanceOf(Refused.class).hasMessageContaining("RDS 설정 표시");
                try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement()) {
                    s.execute("ALTER DATABASE " + SOURCE_DB + " RESET rds.logical_replication");
                }
                RehearsalSourceGuard.verifyServer(e, false);
            } finally {
                dropSourceDb(pg);
            }
        }
    }

    @Test
    void emptinessIsRequiredOnlyWhenCreatingTheSource() throws Exception {
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceDb(pg);
            try {
                Endpoint e = endpointOf(pg);
                try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE public.someone_elses_table (x integer)");
                }
                assertThatThrownBy(() -> RehearsalSourceGuard.verifyServer(e, true))
                        .isInstanceOf(Refused.class).hasMessageContaining("사용자 표");
                // 적재 전 확인은 빈 DB를 요구하지 않는다. 표시만 본다.
                RehearsalSourceGuard.verifyServer(e, false);
                try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement()) {
                    s.execute("DROP TABLE public.someone_elses_table");
                }
                RehearsalSourcePrep.createSynthetic(e);
                assertThat(RehearsalSourcePrep.synthetic().accounts()).hasSize(RehearsalSourcePrep.ACCOUNTS);
                // 두 번째 만들기는 identity 스키마가 있으므로 거절하고 아무것도 넣지 않는다.
                assertThatThrownBy(() -> RehearsalSourcePrep.createSynthetic(e))
                        .isInstanceOf(Refused.class).hasMessageContaining("identity 스키마");
                assertThat(countAccounts(pg)).isEqualTo(RehearsalSourcePrep.ACCOUNTS);
            } finally {
                dropSourceDb(pg);
            }
        }
    }

    @Test
    void syntheticDataUsesOnlyReservedDomainsAndFakeHashes() {
        var snapshot = RehearsalSourcePrep.synthetic();
        assertThat(snapshot.accounts()).hasSize(RehearsalSourcePrep.ACCOUNTS);
        assertThat(snapshot.accounts()).allSatisfy(a -> assertThat(a.primaryEmail()).endsWith("@example.test"));
        assertThat(snapshot.credentials()).allSatisfy(c -> assertThat(c.passwordHash()).startsWith("$2a$SYNTHETIC-HASH-"));
        assertThat(snapshot.accounts().get(0).id().toString()).isEqualTo(RehearsalSourcePrep.syntheticId(0).toString());
    }

    private static Endpoint endpointOf(PostgresSourceFixture pg) {
        return new Endpoint(pg.url(SOURCE_DB), pg.user(), pg.password().toCharArray());
    }

    /** 시험이 만든 고정 이름 DB. 만들기 전에 서버를 확인한다(시험도 접속한 서버를 먼저 본다). */
    private static void createSourceDb(PostgresSourceFixture pg) throws Exception {
        RehearsalSourceGuard.verifyServer(new Endpoint(pg.url("postgres"), pg.user(), pg.password().toCharArray()), false);
        try (Connection admin = pg.admin("postgres"); Statement s = admin.createStatement()) {
            // 이름이 이미 있으면 실패한다. 다른 사람의 DB를 지우지 않는다.
            s.execute("CREATE DATABASE " + SOURCE_DB);
        }
    }

    private static void dropSourceDb(PostgresSourceFixture pg) throws Exception {
        try (Connection admin = pg.admin("postgres"); Statement s = admin.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SOURCE_DB + " WITH (FORCE)");
        }
    }

    private static boolean schemaExists(PostgresSourceFixture pg) throws Exception {
        try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'identity')")) {
            rs.next();
            return rs.getBoolean(1);
        }
    }

    private static long countAccounts(PostgresSourceFixture pg) throws Exception {
        try (Connection c = pg.admin(SOURCE_DB); Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("SELECT count(*) FROM identity.platform_accounts")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
