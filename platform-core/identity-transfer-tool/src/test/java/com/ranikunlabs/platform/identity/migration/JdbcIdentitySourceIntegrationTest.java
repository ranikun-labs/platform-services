package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.ranikunlabs.platform.identity.adapter.jdbc.HistoryProfile;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * RPL-565 원천 읽기 시험. 합성 데이터만 쓴다(TransferTestFixtures.sample). 데이터베이스 이름은 무작위 접미사가 붙고,
 * 닫을 때 이 시험이 만든 것만 지운다. Docker가 없으면 Testcontainers가 실패한다(건너뛰지 않는다).
 */
class JdbcIdentitySourceIntegrationTest {

    private static PostgresSourceFixture pg;
    private static String mainDb;

    @BeforeAll
    static void start() throws Exception {
        pg = new PostgresSourceFixture();
        mainDb = pg.createDatabase("source");
        pg.migrate(mainDb, null);
        pg.seed(mainDb, TransferTestFixtures.sample());
    }

    @AfterAll
    static void stop() throws Exception {
        if (pg != null) {
            pg.close();
        }
    }

    private static JdbcIdentitySource open() {
        return JdbcIdentitySource.open(pg.config(mainDb), pg.profile());
    }

    private static List<String> readAllIds(JdbcIdentitySource source, int pageSize) {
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

    /** 끝까지 읽은 전체 스냅샷. 계정은 UUID 순서로 모은다. */
    private static Snapshot readEverything(JdbcIdentitySource source, int pageSize) {
        List<AccountRow> accounts = new ArrayList<>();
        List<CredentialRow> credentials = new ArrayList<>();
        List<ExternalRow> externals = new ArrayList<>();
        String after = "";
        while (true) {
            Snapshot page = source.readPage(after, pageSize);
            if (page.accounts().isEmpty()) {
                break;
            }
            accounts.addAll(page.accounts());
            credentials.addAll(page.credentials());
            externals.addAll(page.externals());
            after = page.accounts().get(page.accounts().size() - 1).id().toString();
        }
        accounts.sort(Comparator.comparing(a -> a.id().toString()));
        credentials.sort(Comparator.comparing((CredentialRow c) -> c.accountId().toString()).thenComparing(CredentialRow::loginId));
        externals.sort(Comparator.comparing((ExternalRow e) -> e.accountId().toString()).thenComparing(ExternalRow::provider)
                .thenComparing(ExternalRow::providerSubject));
        return new Snapshot(accounts, credentials, externals);
    }

    @Test
    void pagesCoverEveryAccountOnceInKeyOrderAcrossPageBoundaries() {
        for (int pageSize : List.of(1, 2, 3, 10)) {
            try (JdbcIdentitySource source = open()) {
                List<String> ids = readAllIds(source, pageSize);
                assertThat(ids).hasSize(3).doesNotHaveDuplicates().isSorted();
            }
        }
    }

    @Test
    void everyReadBackRowEqualsTheSeededSyntheticValueIncludingMicrosAndNulls() {
        Snapshot seeded = TransferTestFixtures.sample();
        List<AccountRow> expectedAccounts = seeded.accounts().stream()
                .sorted(Comparator.comparing(a -> a.id().toString())).toList();
        List<CredentialRow> expectedCredentials = seeded.credentials().stream()
                .sorted(Comparator.comparing((CredentialRow c) -> c.accountId().toString()).thenComparing(CredentialRow::loginId))
                .toList();
        List<ExternalRow> expectedExternals = seeded.externals().stream()
                .sorted(Comparator.comparing((ExternalRow e) -> e.accountId().toString()).thenComparing(ExternalRow::provider)
                        .thenComparing(ExternalRow::providerSubject))
                .toList();
        try (JdbcIdentitySource source = open()) {
            // 페이지 크기 1로 끝까지 읽는다. 값은 필드 단위로 같아야 한다(999_999 마이크로초, dev_ai_access null 포함).
            Snapshot read = readEverything(source, 1);
            assertThat(read.accounts()).containsExactlyElementsOf(expectedAccounts);
            assertThat(read.credentials()).containsExactlyElementsOf(expectedCredentials);
            assertThat(read.externals()).containsExactlyElementsOf(expectedExternals);
            assertThat(read.accounts()).anyMatch(a -> a.createdAtMicros() % 1_000_000 == 999_999)
                    .anyMatch(a -> a.devAiAccess() == null);
        }
    }

    @Test
    void pageCarriesOnlyCredentialsAndExternalsOfItsOwnAccounts() {
        try (JdbcIdentitySource source = open()) {
            Snapshot first = source.readPage("", 1);
            UUID onlyAccount = first.accounts().get(0).id();
            assertThat(first.credentials()).allMatch(c -> c.accountId().equals(onlyAccount));
            assertThat(first.externals()).allMatch(e -> e.accountId().equals(onlyAccount));
        }
    }

    @Test
    void sessionIsReadOnlyOnTheServerAndTheCodeGateRejectsWriteOrLockingStatements() {
        try (JdbcIdentitySource source = open()) {
            assertThat(source.serverReadOnlySetting()).isEqualTo("on");
            String[] rejected = {
                    "UPDATE identity.platform_accounts SET version = 9",
                    "WITH w AS (DELETE FROM identity.platform_accounts RETURNING 1) SELECT 1",
                    "SELECT 1; DELETE FROM identity.platform_accounts",
                    "SELECT id FROM identity.platform_accounts FOR UPDATE",
                    "SELECT id FROM identity.platform_accounts FOR NO KEY UPDATE",
                    "SELECT id FROM identity.platform_accounts FOR SHARE",
                    "SELECT id FROM identity.platform_accounts FOR KEY SHARE",
                    "SELECT 1 INTO identity.platform_accounts_copy",
            };
            for (String sql : rejected) {
                assertThatThrownBy(() -> source.prepareForTest(sql)).isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void serverRefusesWriteWithSqlstate25006OnAReadOnlySession() throws SQLException {
        // 같은 설정(읽기 전용 REPEATABLE READ 트랜잭션)에서 쓰기 문은 서버가 25006으로 거절한다.
        try (Connection c = pg.admin(mainDb)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
                Throwable refused = catchThrowable(() -> s.execute("UPDATE identity.platform_accounts SET version = 9"));
                assertThat(refused).isInstanceOf(SQLException.class);
                assertThat(((SQLException) refused).getSQLState()).isEqualTo("25006");
            }
            c.rollback();
        }
    }

    @Test
    void realSourceSessionRefusesLargeObjectWriteWithSqlstate25006() throws SQLException {
        // 쓰기 함수는 SELECT로 시작하므로 코드 검사는 통과한다. 거절은 DB 읽기 전용 트랜잭션이 한다(SQLState 25006).
        try (JdbcIdentitySource source = open();
             PreparedStatement p = source.prepareForTest("SELECT lo_create(0)")) {
            Throwable refused = catchThrowable(p::executeQuery);
            assertThat(refused).isInstanceOf(SQLException.class);
            assertThat(((SQLException) refused).getSQLState()).isEqualTo("25006");
        }
    }

    @Test
    void snapshotDoesNotShowChangesMadeByOthersWhileReadingAndTotalsStayTheSame() throws SQLException {
        try (JdbcIdentitySource source = open()) {
            SourceTotals before = source.declaredTotals().orElseThrow();
            Snapshot first = source.readPage("", 1);
            UUID firstId = first.accounts().get(0).id();
            UUID nextId = UUID.fromString(readAllIdsFrom(source, firstId.toString()).get(0));
            String originalEmail = source.readPage(firstId.toString(), 10).accounts().stream()
                    .filter(a -> a.id().equals(nextId)).findFirst().orElseThrow().primaryEmail();
            UUID newcomer = UUID.fromString("ffffffff-ffff-4fff-8fff-ffffffffffff");
            try {
                // 읽는 도중 다른 세션이 바꾸고 새 계정을 넣는다.
                try (Connection admin = pg.admin(mainDb)) {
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
                assertThat(later.accounts()).extracting(AccountRow::id).doesNotContain(newcomer).contains(nextId);
                assertThat(later.accounts()).allMatch(a -> !"changed@example.test".equals(a.primaryEmail()));
                assertThat(source.declaredTotals().orElseThrow()).isEqualTo(before);
            } finally {
                try (Connection admin = pg.admin(mainDb); PreparedStatement p = admin.prepareStatement(
                        "DELETE FROM identity.platform_accounts WHERE id = ?")) {
                    p.setObject(1, newcomer);
                    p.executeUpdate();
                }
                try (Connection admin = pg.admin(mainDb); PreparedStatement p = admin.prepareStatement(
                        "UPDATE identity.platform_accounts SET primary_email = ? WHERE id = ?")) {
                    p.setString(1, originalEmail);
                    p.setObject(2, nextId);
                    p.executeUpdate();
                }
            }
        }
    }

    private static List<String> readAllIdsFrom(JdbcIdentitySource source, String after) {
        List<String> ids = new ArrayList<>();
        source.readPage(after, 10).accounts().forEach(a -> ids.add(a.id().toString()));
        return ids;
    }

    @Test
    void structureMismatchStopsBeforeAnyRowIsRead() throws SQLException {
        String oldDb = pg.createDatabase("source_old");
        pg.migrate(oldDb, "5");
        assertThatThrownBy(() -> JdbcIdentitySource.open(pg.config(oldDb), pg.profile()))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("기대와 다르다")
                .satisfies(e -> assertThat(e.getCause()).isNull());
    }

    @Test
    void profileSchemaDifferentFromTheSchemaReadIsRejectedBeforeOpening() {
        SourceInspectionProfile other = new SourceInspectionProfile("probe", ReconciliationModel.SourceKind.TARGET_IDENTITY,
                "public", Set.of("platform_accounts"), HistoryProfile.platformLegacy());
        assertThatThrownBy(() -> JdbcIdentitySource.open(pg.config(mainDb), other))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("스키마");
    }

    @Test
    void brokenSnapshotStopsReadingAndNeverContinuesAndNeverLeaksConnectionText() throws SQLException {
        String appName = "rpl565-probe-" + UUID.randomUUID().toString().substring(0, 8);
        JdbcIdentitySource source = JdbcIdentitySource.open(pg.config(mainDb, appName), pg.profile());
        try {
            assertThat(readAllIdsFrom(source, "")).isNotEmpty();
            try (Connection admin = pg.admin(mainDb); Statement s = admin.createStatement();
                 ResultSet r = s.executeQuery("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                         + "WHERE application_name = '" + appName + "'")) {
                r.next();
                assertThat(r.getBoolean(1)).isTrue();
            }
            Throwable first = catchThrowable(() -> source.readPage("", 1));
            assertThat(first).isInstanceOf(TransferException.class);
            Throwable second = catchThrowable(() -> source.readPage("", 1));
            assertThat(second).isInstanceOf(TransferException.class).hasMessageContaining("이어 읽지 않는다");
            for (Throwable t : List.of(first, second)) {
                assertThat(t.toString()).doesNotContain(pg.password()).doesNotContain("jdbc:");
                assertThat(t.getCause()).isNull();
            }
        } finally {
            Throwable closed = catchThrowable(source::close);
            // 세션이 이미 끊겼으면 닫기도 분류만 남기는 예외다. 누수 없이 끝난다.
            assertThat(closed == null || closed instanceof TransferException).isTrue();
        }
    }
    /** RPL-565: 원천 식별값은 데이터베이스마다 다르고, 접속 주소·사용자·비밀번호를 드러내지 않는다. */
    @Test
    void sourceIdentityDistinguishesDatabasesAndHidesAddressUserAndPassword() throws SQLException {
        String otherDb = pg.createDatabase("source_ident");
        pg.migrate(otherDb, null);
        String first;
        try (JdbcIdentitySource source = open()) {
            first = source.sourceIdentity();
        }
        try (JdbcIdentitySource sameDbOtherApp = JdbcIdentitySource.open(pg.config(mainDb, "other-app"), pg.profile())) {
            assertThat(sameDbOtherApp.sourceIdentity()).isEqualTo(first);
        }
        try (JdbcIdentitySource other = JdbcIdentitySource.open(pg.config(otherDb), pg.profile())) {
            assertThat(other.sourceIdentity()).isNotEqualTo(first);
            assertThat(first).startsWith("pg:").endsWith(":identity");
            assertThat(first).matches("pg:[0-9a-f]{16}:[0-9a-f]{16}:identity");
            assertThat(first).doesNotContain(pg.password()).doesNotContain("postgres").doesNotContain("127.0.0.1")
                    .doesNotContain(mainDb).doesNotContain("@");
        }
    }
}
