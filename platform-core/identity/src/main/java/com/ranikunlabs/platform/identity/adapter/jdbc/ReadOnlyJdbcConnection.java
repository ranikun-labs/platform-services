package com.ranikunlabs.platform.identity.adapter.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.regex.Pattern;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;

/**
 * JDBC session that is opened and marked read-only before any inspection query is run.
 *
 * <p>The transaction-level PostgreSQL guard is intentional. The inspector also contains only
 * metadata/history SELECT statements, so the connection flag is defense in depth rather than the
 * sole read-only guarantee.
 */
public final class ReadOnlyJdbcConnection implements AutoCloseable {

    private final Connection connection;
    private final String logicalName;

    private ReadOnlyJdbcConnection(Connection connection, String logicalName) {
        this.connection = connection;
        this.logicalName = logicalName;
    }

    public static ReadOnlyJdbcConnection open(JdbcSourceConfiguration source) throws SQLException {
        return open(source, "SET TRANSACTION READ ONLY");
    }

    /**
     * 전체를 한 스냅샷으로 읽는 세션. 첫 문장이 트랜잭션을 열므로 격리 수준을 먼저 정한다. 읽는 도중 원천이 바뀌어도
     * 이 트랜잭션은 시작 시점의 모습을 계속 본다.
     */
    public static ReadOnlyJdbcConnection openRepeatableRead(JdbcSourceConfiguration source) throws SQLException {
        return open(source, "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
    }

    /**
     * SELECT 문만 준비한다. 쓰기 문은 여기서 거절한다. 읽기 전용 트랜잭션이 DB 쪽에서도 쓰기를 막는다.
     */
    public PreparedStatement prepareSelect(String sql) throws SQLException {
        // 보조 검사다. 실제 보장은 DB의 읽기 전용 트랜잭션이다(쓰기는 25006으로 거절된다).
        if (sql == null || !sql.stripLeading().regionMatches(true, 0, "SELECT ", 0, 7)
                || sql.indexOf(';') >= 0 || LOCKING_CLAUSE.matcher(sql).find() || INTO_CLAUSE.matcher(sql).find()) {
            throw new IllegalArgumentException("only a plain SELECT may run on the read-only session");
        }
        return connection.prepareStatement(sql);
    }

    private static final Pattern LOCKING_CLAUSE =
            Pattern.compile("(?i)\\bFOR\\s+(NO\\s+KEY\\s+UPDATE|KEY\\s+SHARE|UPDATE|SHARE)\\b");
    private static final Pattern INTO_CLAUSE = Pattern.compile("(?i)\\bINTO\\b");

    private static ReadOnlyJdbcConnection open(JdbcSourceConfiguration source, String transactionSql) throws SQLException {
        char[] password = source.passwordCopy();
        Connection connection = null;
        try {
            connection = DriverManager.getConnection(
                    source.jdbcUrl(), source.username(), new String(password));
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute(transactionSql);
            }
            return new ReadOnlyJdbcConnection(connection, source.logicalName());
        } catch (SQLException failure) {
            closeAfterOpenFailure(connection);
            throw new SourceInspectionException(
                    source.logicalName(), "open read-only JDBC session", failure);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    public boolean isReadOnly() {
        try {
            return connection.isReadOnly();
        } catch (SQLException failure) {
            throw new SourceInspectionException(logicalName, "read JDBC session mode", failure);
        }
    }

    Connection connection() {
        return connection;
    }

    @Override
    public void close() throws SQLException {
        SQLException failure = null;
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure = rollbackFailure;
        }
        try {
            connection.close();
        } catch (SQLException closeFailure) {
            if (failure == null) {
                failure = closeFailure;
            } else {
                failure.addSuppressed(closeFailure);
            }
        }
        if (failure != null) {
            throw new SourceInspectionException(logicalName, "close read-only JDBC session", failure);
        }
    }

    private static void closeAfterOpenFailure(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // Never attach the driver's URL-bearing diagnostic as a public suppressed cause.
        }
    }
}
