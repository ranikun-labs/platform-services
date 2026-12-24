package com.ranikunlabs.platform.foundation.idempotency.pg;

import com.ranikunlabs.platform.foundation.idempotency.IdempotencyGuard;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyRecord;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyScope;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyStore;
import com.ranikunlabs.platform.foundation.idempotency.IdempotentWriteRejectedException;
import com.ranikunlabs.platform.foundation.idempotency.RequestFingerprint;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * PostgreSQL 참조 구현(시험 전용). 업무 행과 guard 기록을 한 JDBC 트랜잭션에 쓴다.
 *
 * <p>순서: (1) 업무 행 INSERT, (2) guard 기록 INSERT, (3) COMMIT. (1)이 거절되면 기록은 시도하지 않고 롤백한다.
 * (2)의 23505(guard 유일성 위반)는 "이미 기록됨"이므로 새 연결에서 승자 기록을 읽어 재생 또는 충돌로 판정한다.
 * 운영 코드가 아니다. 스키마는 시험 클래스가 만든다(Flyway migration을 추가하지 않는다).
 */
final class PgIdempotencyStore implements IdempotencyStore {

    static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    private final String url;
    private final String user;
    private final String password;

    PgIdempotencyStore(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    @Override
    public IdempotencyOutcome createOnce(IdempotencyScope scope, String requestFingerprint, String resourceId) {
        RequestFingerprint.requireWellFormed(requestFingerprint);
        String guardKey = IdempotencyGuard.keyOf(scope);
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                insertResource(connection, resourceId);
                insertRecord(connection, guardKey, requestFingerprint, resourceId);
                connection.commit();
                return new IdempotencyOutcome.Created(resourceId);
            } catch (GuardConflict conflict) {
                connection.rollback();
            } catch (BusinessRejected rejected) {
                connection.rollback();
                throw new IdempotentWriteRejectedException("business write rejected; nothing committed", rejected.getCause());
            } catch (SQLException unexpected) {
                connection.rollback();
                throw new IdempotentWriteRejectedException("record write failed; nothing committed", unexpected);
            }
        } catch (SQLException connectionFailure) {
            throw new IdempotentWriteRejectedException("connection or rollback failed; nothing committed", connectionFailure);
        }
        return replayOrReject(guardKey, requestFingerprint);
    }

    @Override
    public Optional<IdempotencyRecord> find(IdempotencyScope scope) {
        String guardKey = IdempotencyGuard.keyOf(scope);
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT fingerprint, resource_id FROM idempotency_records WHERE guard_key = ?")) {
            statement.setString(1, guardKey);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new IdempotencyRecord(scope, rs.getString(1), rs.getString(2)));
            }
        } catch (SQLException failure) {
            throw new IdempotentWriteRejectedException("record read failed", failure);
        }
    }

    private IdempotencyOutcome replayOrReject(String guardKey, String requestFingerprint) {
        try (Connection connection = open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT fingerprint, resource_id FROM idempotency_records WHERE guard_key = ?")) {
            statement.setString(1, guardKey);
            try (ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    throw new IdempotentWriteRejectedException("guard conflict without a visible record", null);
                }
                if (!rs.getString(1).equals(requestFingerprint)) {
                    return new IdempotencyOutcome.KeyReused();
                }
                return new IdempotencyOutcome.Replayed(rs.getString(2));
            }
        } catch (SQLException failure) {
            throw new IdempotentWriteRejectedException("winner read failed", failure);
        }
    }

    private void insertResource(Connection connection, String resourceId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO idempotency_resources(id) VALUES (?)")) {
            statement.setString(1, resourceId);
            statement.executeUpdate();
        } catch (SQLException rejected) {
            throw new BusinessRejected(rejected);
        }
    }

    private void insertRecord(Connection connection, String guardKey, String fingerprint, String resourceId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO idempotency_records(guard_key, fingerprint, resource_id) VALUES (?, ?, ?)")) {
            statement.setString(1, guardKey);
            statement.setString(2, fingerprint);
            statement.setString(3, resourceId);
            statement.executeUpdate();
        } catch (SQLException failure) {
            if (SQLSTATE_UNIQUE_VIOLATION.equals(failure.getSQLState())) {
                throw new GuardConflict(failure);
            }
            throw failure;
        }
    }

    private Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    /** 업무 행 거절(예: 같은 리소스 ID). 원인 SQLException을 보존한다. */
    private static final class BusinessRejected extends RuntimeException {
        BusinessRejected(SQLException cause) {
            super(cause);
        }
    }

    /** guard 유일성 위반. 승자가 이미 커밋했다는 뜻이다. */
    private static final class GuardConflict extends RuntimeException {
        GuardConflict(SQLException cause) {
            super(cause);
        }
    }
}
