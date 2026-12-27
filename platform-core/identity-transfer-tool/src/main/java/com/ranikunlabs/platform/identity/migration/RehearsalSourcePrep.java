package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;

/**
 * 준비용 합성 원천을 만든다. 운영자가 미리 만든 빈 DB(고정 이름)에 Migration V1~V6을 적용하고 합성 데이터를 넣는다.
 * 실제 회원 값, 실제 이메일 키, 실제 원천 주소는 쓰지 않는다. 예약 도메인 {@code .test}, 가짜 해시, 결정적 UUID만 쓴다.
 *
 * <p>이 클래스는 DB를 만들거나 지우지 않는다. 서버 확인은 {@link RehearsalSourceGuard}가 쓰기 전에 한다.
 * 데이터 넣기는 한 트랜잭션이다. 마이그레이션은 Flyway가 적용한 만큼 남을 수 있으므로, 실패하면 운영자가 빈 DB로 되돌린 뒤 다시 한다.
 */
public final class RehearsalSourcePrep {

    public static final int ACCOUNTS = 300;
    /** 사본 행을 넣는 계정 수(목록 앞의 계정 ID 순서). */
    public static final int COPY_ACCOUNTS = 30;

    private static final String MICROS = "(TIMESTAMPTZ 'epoch' + (? || ' microseconds')::interval)";

    private RehearsalSourcePrep() {
    }

    /** 원천을 만든다. 거절은 {@link IdentityTransferOperator.Refused}, 쓰기가 시작된 뒤 실패는 {@link TransferException}이다. */
    public static void createSynthetic(RehearsalSourceGuard.Endpoint endpoint) {
        RehearsalSourceGuard.verifyServer(endpoint, true);
        String password = new String(endpoint.password());
        try {
            Flyway.configure().dataSource(endpoint.url(), endpoint.user(), password).schemas("identity")
                    .locations("classpath:db/migration").load().migrate();
        } catch (RuntimeException failed) {
            throw new TransferException("원천 마이그레이션이 실패했다. 쓰기가 시작됐을 수 있다. 빈 DB로 되돌린 뒤 다시 한다");
        }
        try (Connection c = DriverManager.getConnection(endpoint.url(), endpoint.user(), password)) {
            c.setAutoCommit(false);
            insert(c, synthetic());
            c.commit();
        } catch (SQLException failed) {
            throw new TransferException("합성 데이터 넣기가 실패했다. 빈 DB로 되돌린 뒤 다시 한다(도구는 DB를 지우지 않는다)");
        }
    }

    /** 결정적 합성 스냅샷: 계정 300개, 모두 비밀번호 있음, 외부 연결 없음. */
    public static Snapshot synthetic() {
        List<AccountRow> accounts = new ArrayList<>();
        List<CredentialRow> credentials = new ArrayList<>();
        String[] statuses = {"ACTIVE", "INACTIVE", "SUSPENDED"};
        for (int i = 0; i < ACCOUNTS; i++) {
            UUID id = syntheticId(i);
            accounts.add(new AccountRow(id, statuses[i % 3], "user" + i + "@example.test",
                    1_700_000_000_000_000L + i, 1_700_000_100_000_000L + i, i % 3, i % 2 == 0 ? "GRANTED" : null));
            credentials.add(new CredentialRow(id, "synthetic-login-" + i, "$2a$SYNTHETIC-HASH-" + i, i % 3));
        }
        return new Snapshot(accounts, credentials, List.<ExternalRow>of());
    }

    /** 결정적 합성 계정 UUID(소문자). */
    public static UUID syntheticId(int i) {
        return UUID.nameUUIDFromBytes(("rehearsal-account-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static void insert(Connection c, Snapshot snapshot) throws SQLException {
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
    }
}
