package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceInspector;
import com.ranikunlabs.platform.identity.adapter.jdbc.ReadOnlyJdbcConnection;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionException;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.adapter.jdbc.StructuralInspectionResult;
import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RefusalBeforeWrite;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL 원천을 읽기 전용으로 읽는 이관 원천 구현(운영자 전용 모듈). 쓰기 문은 세션이 거절하고(SELECT만 받는다),
 * 읽기 전용 REPEATABLE READ 트랜잭션 하나에서 전 페이지를 읽어 스냅샷이 페이지 사이에서 바뀌지 않는다.
 *
 * <p>계약:
 * <ul>
 *   <li>열 때 구조와 Migration 이력을 먼저 확인한다. 기대와 다르면 한 행도 읽지 않고 예외다.</li>
 *   <li>페이지는 계정 UUID 순서로 자른다. 페이지의 자격 증명과 외부 계정 행은 같은 페이지 계정의 것만 읽는다.</li>
 *   <li>읽기 도중 세션이 끊기면 그 뒤 호출은 모두 예외다. 끊긴 뒤 이어 읽지 않는다.</li>
 *   <li>예외 메시지에는 접속 정보·행 값을 넣지 않는다. 원래 예외는 원인으로 붙이지 않는다(분류만 남긴다).</li>
 * </ul>
 *
 * <p>실행 진입점, 접속 설정, DB 주소는 여기에 없다. 호출자가 설정과 프로파일을 넘긴다.
 */
public final class JdbcIdentitySource implements Source, AutoCloseable {

    private static final String SCHEMA = IdentityDatabaseSchema.NAME + ".";
    private static final String TIME_MICROS = "(EXTRACT(EPOCH FROM %s) * 1000000)::bigint";

    private final ReadOnlyJdbcConnection session;
    private final String identity;
    private boolean broken;

    private JdbcIdentitySource(ReadOnlyJdbcConnection session, String identity) {
        this.session = session;
        this.identity = identity;
    }

    @Override
    public String sourceIdentity() {
        return identity;
    }

    /** 구조와 이력을 확인한 뒤 스냅샷 세션을 연다. 기대와 다르면 읽기 전에 예외다. */
    public static JdbcIdentitySource open(JdbcSourceConfiguration config, SourceInspectionProfile profile) {
        // 프로파일 스키마가 이 리더가 읽는 스키마와 다르면 아무것도 열지 않는다.
        if (!IdentityDatabaseSchema.NAME.equals(profile.schema())) {
            throw new TransferException("프로파일 스키마가 읽는 스키마와 다르다. 읽지 않는다");
        }
        StructuralInspectionResult inspection;
        try {
            inspection = new JdbcSourceInspector().inspect(config, profile);
        } catch (SourceInspectionException e) {
            throw new TransferException("원천 구조 확인 실패(" + IdentityTransferRunner.diagnosis(e) + "). 읽지 않는다");
        }
        if (!inspection.isExpected()) {
            // 구조·이력 판정 불일치도 열기 단계에서 읽기 전에 멈춘다. 쓰기 0건이므로 종료 2(쓰기 전 거절)다.
            throw new RefusalBeforeWrite("SOURCE_STRUCTURE_MISMATCH", "원천 구조 또는 Migration 이력이 기대와 다르다(" + inspection.state()
                    + "). 읽기 전에 멈춘다");
        }
        ReadOnlyJdbcConnection session;
        try {
            session = ReadOnlyJdbcConnection.openRepeatableRead(config);
        } catch (SQLException | SourceInspectionException e) {
            throw new TransferException("원천 스냅샷 열기 실패(" + IdentityTransferRunner.diagnosis(e) + ")");
        }
        // 식별값은 주소 지문과, 실제로 연결된 세션의 DB 이름 해시를 함께 쓴다. 주소 쪽 값만으로는 접속 대상을 증명하지 못한다.
        String database;
        try (PreparedStatement statement = session.prepareSelect("SELECT current_database()");
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                throw new SQLException("current_database() 결과가 없다");
            }
            database = result.getString(1);
        } catch (SQLException e) {
            try {
                session.close();
            } catch (SQLException | SourceInspectionException ignored) {
                // 닫기 실패는 분류만 남기고 원래 실패를 가리지 않는다.
            }
            throw new TransferException("원천 식별값 읽기 실패(" + IdentityTransferRunner.diagnosis(e) + ")");
        }
        return new JdbcIdentitySource(session,
                "pg:" + config.sourceFingerprint() + ":" + sha16(database) + ":" + profile.schema());
    }

    private static String sha16(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다");
        }
    }

    @Override
    public Snapshot readPage(String afterAccountId, int limit) {
        requireUsable();
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        try {
            List<AccountRow> accounts = readAccounts(afterAccountId, limit);
            List<UUID> ids = accounts.stream().map(AccountRow::id).toList();
            if (ids.isEmpty()) {
                return new Snapshot(List.of(), List.of(), List.of());
            }
            return new Snapshot(accounts, readCredentials(ids), readExternals(ids));
        } catch (SQLException e) {
            broken = true;
            throw new TransferException("원천 읽기 실패(" + IdentityTransferRunner.diagnosis(e) + "). 스냅샷을 이어 읽지 않는다");
        }
    }

    @Override
    public Optional<SourceTotals> declaredTotals() {
        requireUsable();
        String sql = "SELECT (SELECT count(*) FROM " + SCHEMA + "platform_accounts), "
                + "(SELECT count(*) FROM " + SCHEMA + "password_credentials), "
                + "(SELECT count(*) FROM " + SCHEMA + "external_identities)";
        try (PreparedStatement statement = session.prepareSelect(sql);
             ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                throw new SQLException("no totals row");
            }
            return Optional.of(new SourceTotals(result.getLong(1), result.getLong(2), result.getLong(3)));
        } catch (SQLException e) {
            broken = true;
            throw new TransferException("원천 총수 읽기 실패(" + IdentityTransferRunner.diagnosis(e) + ")");
        }
    }

    @Override
    public void close() {
        try {
            session.close();
        } catch (SQLException | SourceInspectionException e) {
            throw new TransferException("원천 세션 닫기 실패(" + IdentityTransferRunner.diagnosis(e) + ")");
        }
    }

    /** 시험용 진단: 세션이 DB에서 읽기 전용으로 열렸는지 서버 설정으로 확인한다. */
    String serverReadOnlySetting() {
        requireUsable();
        try (PreparedStatement statement = session.prepareSelect("SELECT current_setting('transaction_read_only')");
             ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getString(1);
        } catch (SQLException e) {
            broken = true;
            throw new TransferException("원천 설정 읽기 실패(" + IdentityTransferRunner.diagnosis(e) + ")");
        }
    }

    /** 시험용: 쓰기 문이 세션 입구에서 거절되는지 확인한다. */
    PreparedStatement prepareForTest(String sql) throws SQLException {
        return session.prepareSelect(sql);
    }

    private void requireUsable() {
        if (broken) {
            throw new TransferException("원천 스냅샷이 끊겨 이어 읽지 않는다");
        }
    }

    private List<AccountRow> readAccounts(String afterAccountId, int limit) throws SQLException {
        String columns = "id, status, primary_email, " + String.format(TIME_MICROS, "created_at") + ", "
                + String.format(TIME_MICROS, "updated_at") + ", version, dev_ai_access";
        boolean first = afterAccountId == null || afterAccountId.isEmpty();
        String sql = "SELECT " + columns + " FROM " + SCHEMA + "platform_accounts "
                + (first ? "" : "WHERE id > ? ") + "ORDER BY id LIMIT ?";
        List<AccountRow> rows = new ArrayList<>();
        try (PreparedStatement statement = session.prepareSelect(sql)) {
            int index = 1;
            if (!first) {
                statement.setObject(index++, UUID.fromString(afterAccountId));
            }
            statement.setInt(index, limit);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(new AccountRow((UUID) result.getObject(1), result.getString(2), result.getString(3),
                            result.getLong(4), result.getLong(5), result.getLong(6), result.getString(7)));
                }
            }
        }
        return rows;
    }

    private List<CredentialRow> readCredentials(List<UUID> ids) throws SQLException {
        String sql = "SELECT account_id, login_id, password_hash, credential_revision FROM " + SCHEMA
                + "password_credentials WHERE account_id = ANY(?) ORDER BY account_id, login_id";
        List<CredentialRow> rows = new ArrayList<>();
        try (PreparedStatement statement = session.prepareSelect(sql)) {
            Array array = statement.getConnection().createArrayOf("uuid", ids.toArray());
            statement.setArray(1, array);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(new CredentialRow((UUID) result.getObject(1), result.getString(2),
                            result.getString(3), result.getLong(4)));
                }
            }
        }
        return rows;
    }

    private List<ExternalRow> readExternals(List<UUID> ids) throws SQLException {
        String sql = "SELECT account_id, provider, provider_subject, " + String.format(TIME_MICROS, "created_at")
                + " FROM " + SCHEMA + "external_identities WHERE account_id = ANY(?) ORDER BY id";
        List<ExternalRow> rows = new ArrayList<>();
        try (PreparedStatement statement = session.prepareSelect(sql)) {
            Array array = statement.getConnection().createArrayOf("uuid", ids.toArray());
            statement.setArray(1, array);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(new ExternalRow((UUID) result.getObject(1), result.getString(2),
                            result.getString(3), result.getLong(4)));
                }
            }
        }
        return rows;
    }
}
