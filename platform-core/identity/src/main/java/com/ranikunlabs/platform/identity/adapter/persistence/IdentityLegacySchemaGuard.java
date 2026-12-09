package com.ranikunlabs.platform.identity.adapter.persistence;

import org.flywaydb.core.Flyway;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/** Prevents schema binding from silently forking an existing public Identity database. */
public final class IdentityLegacySchemaGuard {

    private static final String PUBLIC_SCHEMA = "public";
    private static final String LEGACY_HISTORY_TABLE = IdentityDatabaseSchema.FLYWAY_HISTORY_TABLE;

    /** Waits between connection attempts; injectable so tests never sleep. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final Sleeper sleeper;

    public IdentityLegacySchemaGuard() {
        this(Thread::sleep);
    }

    IdentityLegacySchemaGuard(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    /**
     * This method is the FlywayMigrationStrategy seam. It must inspect first and invoke Flyway only
     * after the legacy-state check has passed.
     */
    public void migrate(Flyway flyway) {
        try {
            assertNoLegacyIdentityState(
                    flyway.getConfiguration().getDataSource(),
                    flyway.getConfiguration().getConnectRetries(),
                    flyway.getConfiguration().getConnectRetriesInterval());
        } catch (SQLException exception) {
            throw new IllegalStateException(
                    "Unable to verify legacy Shared Identity persistence; Identity migration is blocked.",
                    exception);
        }
        flyway.migrate();
    }

    void assertNoLegacyIdentityState(DataSource dataSource, int connectRetries, int maxIntervalSeconds)
            throws SQLException {
        try (Connection connection = openConnection(dataSource, connectRetries, maxIntervalSeconds)) {
            if (!publicIdentityTables(connection).isEmpty() || hasLegacyIdentityHistory(connection)) {
                throw new IdentityLegacySchemaDetectedException();
            }
        }
    }

    /**
     * Only connection acquisition is retried, with Flyway's own backoff (1s, doubling, capped by the connect
     * retries interval) and Flyway's spring.flyway.connect-retries count. With the default of 0 this is a single
     * attempt, identical to the previous behavior. After the last failure the SQLException propagates and the
     * caller blocks startup (fail-closed).
     */
    private Connection openConnection(DataSource dataSource, int connectRetries, int maxIntervalSeconds)
            throws SQLException {
        long waitSeconds = 1;
        for (int attempt = 0; ; attempt++) {
            try {
                return dataSource.getConnection();
            } catch (SQLException exception) {
                if (attempt >= connectRetries) {
                    throw exception;
                }
                try {
                    sleeper.sleep(waitSeconds * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    exception.addSuppressed(interrupted);
                    throw exception;
                }
                waitSeconds = Math.min(waitSeconds * 2, Math.max(1, maxIntervalSeconds));
            }
        }
    }

    private Set<String> publicIdentityTables(Connection connection) throws SQLException {
        Set<String> tables = new HashSet<>();
        String placeholders = String.join(", ", IdentityDatabaseSchema.TABLES.stream()
                .map(table -> "?")
                .toList());
        String sql = "SELECT relation.relname FROM pg_catalog.pg_class relation "
                + "JOIN pg_catalog.pg_namespace namespace_ref ON namespace_ref.oid = relation.relnamespace "
                + "WHERE namespace_ref.nspname = ? AND relation.relkind IN ('r', 'p') "
                + "AND relation.relname IN (" + placeholders + ")";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, PUBLIC_SCHEMA);
            int parameter = 2;
            for (String table : IdentityDatabaseSchema.TABLES) {
                statement.setString(parameter++, table);
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    tables.add(result.getString(1));
                }
            }
        }
        return tables;
    }

    private boolean hasLegacyIdentityHistory(Connection connection) throws SQLException {
        if (!tableExists(connection, PUBLIC_SCHEMA, LEGACY_HISTORY_TABLE)) {
            return false;
        }
        // A visible catalog entry with unreadable history must block startup rather than look absent.
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version, description FROM public.flyway_schema_history")) {
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    if (IdentityDatabaseSchema.isLegacyIdentityHistorySignature(
                            result.getString("version"), result.getString("description"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean tableExists(Connection connection, String schema, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_catalog.pg_class relation "
                        + "JOIN pg_catalog.pg_namespace namespace_ref ON namespace_ref.oid = relation.relnamespace "
                        + "WHERE namespace_ref.nspname = ? AND relation.relname = ? "
                        + "AND relation.relkind IN ('r', 'p', 'v', 'm', 'f')")) {
            statement.setString(1, schema);
            statement.setString(2, table);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }
}
