package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * RPL-565 원천 읽기 시험. 합성 데이터만 쓴다(TransferTestFixtures.sample). Docker가 없으면 Testcontainers가 실패한다(건너뛰지 않는다).
 */
class JdbcIdentitySourceIntegrationTest {

    private static PostgresSourceFixture pg;

    @BeforeAll
    static void start() throws SQLException {
        pg = new PostgresSourceFixture();
        pg.createDatabase("source_main");
        pg.migrate("source_main", null);
        pg.seed("source_main", TransferTestFixtures.sample());
    }

    @AfterAll
    static void stop() {
        if (pg != null) {
            pg.close();
        }
    }

    private static List<String> readAll(JdbcIdentitySource source, int pageSize) {
        List<String> ids = new ArrayList<>();
        String after = "";
        while (true) {
            Snapshot page = source.readPage(after, pageSize);
            if (page.accounts().isEmpty()) {
                return ids;
            }
            for (AccountRow account : page.accounts()) {
                ids.add(account.id().toString());
                after = account.id().toString();
            }
        }
    }

    @Test
    void pagesCoverEveryAccountOnceInKeyOrderAcrossPageBoundaries() {
        for (int pageSize : List.of(1, 2, 3, 10)) {
            try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config("source_main"), pg.profile())) {
                List<String> ids = readAll(source, pageSize);
                assertThat(ids).hasSize(3).doesNotHaveDuplicates().isSorted();
            }
        }
    }

    @Test
    void pageCarriesOnlyCredentialsAndExternalsOfItsOwnAccounts() {
        try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config("source_main"), pg.profile())) {
            Snapshot first = source.readPage("", 1);
            UUID onlyAccount = first.accounts().get(0).id();
            assertThat(first.credentials()).allMatch(c -> c.accountId().equals(onlyAccount));
            assertThat(first.externals()).allMatch(e -> e.accountId().equals(onlyAccount));
        }
    }

    @Test
    void sessionIsReadOnlyOnTheServerAndRejectsWriteStatementsBeforeTheDatabase() throws SQLException {
        try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config("source_main"), pg.profile())) {
            assertThat(source.serverReadOnlySetting()).isEqualTo("on");
            assertThatThrownBy(() -> source.prepareForTest("UPDATE identity.platform_accounts SET version = 9"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> source.prepareForTest("WITH w AS (DELETE FROM identity.platform_accounts RETURNING 1) SELECT 1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // DB 쪽 거절: 같은 읽기 전용 설정의 세션에서 쓰기 문은 서버가 거부한다.
        try (Connection c = pg.admin("source_main")) {
            c.setReadOnly(true);
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SET TRANSACTION READ ONLY");
                assertThatThrownBy(() -> s.execute("UPDATE identity.platform_accounts SET version = 9"))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("read-only");
            }
            c.rollback();
        }
    }

    @Test
    void snapshotDoesNotShowChangesMadeByOthersWhileReadingAndTotalsStayTheSame() throws SQLException {
        try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config("source_main"), pg.profile())) {
            SourceTotals before = source.declaredTotals().orElseThrow();
            Snapshot first = source.readPage("", 1);
            UUID firstId = first.accounts().get(0).id();
            UUID nextId = UUID.fromString(readAllFrom(source, firstId.toString()).get(0));

            String originalEmail = readAllAccountsFrom(source, firstId.toString()).stream()
                    .filter(a -> a.id().equals(nextId)).findFirst().orElseThrow().primaryEmail();
            // 읽는 도중 다른 세션이 바꾸고 새 계정을 넣는다. 시험이 끝나면 되돌려 다른 시험의 전제를 지킨다.
            UUID newcomer = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff");
            try {
            try (Connection admin = pg.admin("source_main")) {
                admin.setAutoCommit(true);
                try (PreparedStatement p = admin.prepareStatement(
                        "UPDATE identity.platform_accounts SET primary_email = 'changed@example.test' WHERE id = ?")) {
                    p.setObject(1, nextId);
                    p.executeUpdate();
                }
                try (PreparedStatement p = admin.prepareStatement(
                        "INSERT INTO identity.platform_accounts (id, status, primary_email, created_at, updated_at, version) "
                                + "VALUES (?, 'ACTIVE', 'new@example.test', now(), now(), 0)")) {
                    p.setObject(1, newcomer);
                    p.executeUpdate();
                }
            }

            // 스냅샷은 읽기 시작 때의 모습이다: 바뀐 이메일과 새 계정이 보이지 않는다.
            Snapshot later = source.readPage(firstId.toString(), 10);
            assertThat(later.accounts()).extracting(AccountRow::id).doesNotContain(newcomer);
            assertThat(later.accounts()).allMatch(a -> !"changed@example.test".equals(a.primaryEmail()));
            assertThat(later.accounts()).extracting(AccountRow::id).contains(nextId);
            assertThat(source.declaredTotals().orElseThrow()).isEqualTo(before);
            } finally {
                try (Connection admin = pg.admin("source_main"); PreparedStatement p = admin.prepareStatement(
                        "DELETE FROM identity.platform_accounts WHERE id = ?")) {
                    p.setObject(1, newcomer);
                    p.executeUpdate();
                }
                try (Connection admin = pg.admin("source_main"); PreparedStatement p = admin.prepareStatement(
                        "UPDATE identity.platform_accounts SET primary_email = ? WHERE id = ?")) {
                    p.setString(1, originalEmail);
                    p.setObject(2, nextId);
                    p.executeUpdate();
                }
            }
        }
    }

    private static List<AccountRow> readAllAccountsFrom(JdbcIdentitySource source, String after) {
        return new ArrayList<>(source.readPage(after, 10).accounts());
    }

    private static List<String> readAllFrom(JdbcIdentitySource source, String after) {
        Snapshot page = source.readPage(after, 10);
        List<String> ids = new ArrayList<>();
        page.accounts().forEach(a -> ids.add(a.id().toString()));
        return ids;
    }

    @Test
    void structureMismatchStopsBeforeAnyRowIsRead() throws SQLException {
        pg.createDatabase("source_old");
        pg.migrate("source_old", "5");
        assertThatThrownBy(() -> JdbcIdentitySource.open(pg.config("source_old"), pg.profile()))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("기대와 다르다")
                .satisfies(e -> assertThat(e.getCause()).isNull());
    }

    @Test
    void brokenSnapshotStopsReadingAndNeverContinuesAndNeverLeaksConnectionText() throws SQLException {
        String appName = "rpl565-probe-" + UUID.randomUUID().toString().substring(0, 8);
        JdbcIdentitySource source = JdbcIdentitySource.open(pg.config("source_main", appName), pg.profile());
        assertThat(readAllFrom(source, "")).isNotEmpty();
        try (Connection admin = pg.admin("source_main"); Statement s = admin.createStatement();
             ResultSet r = s.executeQuery("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                     + "WHERE application_name = '" + appName + "'")) {
            r.next();
            assertThat(r.getBoolean(1)).isTrue();
        }
        Throwable first = org.assertj.core.api.Assertions.catchThrowable(() -> source.readPage("", 1));
        assertThat(first).isInstanceOf(TransferException.class);
        Throwable second = org.assertj.core.api.Assertions.catchThrowable(() -> source.readPage("", 1));
        assertThat(second).isInstanceOf(TransferException.class).hasMessageContaining("이어 읽지 않는다");
        for (Throwable t : List.of(first, second)) {
            assertThat(t.toString()).doesNotContain(pg.password()).doesNotContain("jdbc:");
            assertThat(t.getCause()).isNull();
        }
    }
}
