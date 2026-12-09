package com.ranikunlabs.platform.identity.adapter.persistence;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Docker-free tests of connection-acquisition retry in the legacy schema guard. */
class IdentityLegacySchemaGuardConnectRetryTest {

    private final List<Long> sleeps = new ArrayList<>();
    private final IdentityLegacySchemaGuard guard = new IdentityLegacySchemaGuard(sleeps::add);

    @Test
    void zeroRetriesFailsOnTheFirstAttemptWithTheExistingBlockedException() {
        FlakyDataSource dataSource = new FlakyDataSource(1);

        assertThatThrownBy(() -> guard.migrate(flyway(dataSource, 0)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to verify legacy Shared Identity persistence; Identity migration is blocked.")
                .hasCauseInstanceOf(SQLException.class);
        assertThat(dataSource.attempts).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void retriesUntilConnectionSucceedsWithDoublingBackoff() {
        FlakyDataSource dataSource = new FlakyDataSource(3);

        assertThatCode(() -> guard.assertNoLegacyIdentityState(dataSource, 5, 120)).doesNotThrowAnyException();
        assertThat(dataSource.attempts).isEqualTo(4);
        assertThat(sleeps).containsExactly(1000L, 2000L, 4000L);
    }

    @Test
    void backoffIsCappedByTheConnectRetriesInterval() {
        FlakyDataSource dataSource = new FlakyDataSource(4);

        assertThatCode(() -> guard.assertNoLegacyIdentityState(dataSource, 5, 3)).doesNotThrowAnyException();
        assertThat(sleeps).containsExactly(1000L, 2000L, 3000L, 3000L);
    }

    @Test
    void exhaustedRetriesStillBlockStartupWithTheExistingException() {
        FlakyDataSource dataSource = new FlakyDataSource(Integer.MAX_VALUE);

        assertThatThrownBy(() -> guard.migrate(flyway(dataSource, 2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to verify legacy Shared Identity persistence; Identity migration is blocked.");
        assertThat(dataSource.attempts).isEqualTo(3);
        assertThat(sleeps).containsExactly(1000L, 2000L);
    }

    @Test
    void interruptRestoresTheFlagAndFails() {
        IdentityLegacySchemaGuard interrupted = new IdentityLegacySchemaGuard(millis -> {
            throw new InterruptedException();
        });
        try {
            assertThatThrownBy(() -> interrupted.assertNoLegacyIdentityState(new FlakyDataSource(5), 3, 120))
                    .isInstanceOf(SQLException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private static Flyway flyway(DataSource dataSource, int retries) {
        return Flyway.configure().dataSource(dataSource).connectRetries(retries).load();
    }

    /** Fails the first {@code failures} getConnection calls, then returns an empty-catalog connection. */
    private static final class FlakyDataSource implements DataSource {
        private final int failures;
        int attempts;

        FlakyDataSource(int failures) {
            this.failures = failures;
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (++attempts <= failures) {
                throw new SQLException("Aurora is resuming");
            }
            return proxy(Connection.class, (name, args) -> {
                if (name.equals("prepareStatement")) {
                    return proxy(PreparedStatement.class, (n, a) -> n.equals("executeQuery")
                            ? proxy(ResultSet.class, (rn, ra) -> rn.equals("next") ? false : defaultValue(rn))
                            : defaultValue(n));
                }
                return defaultValue(name);
            });
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return getConnection();
        }

        @Override public java.io.PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(java.io.PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public java.util.logging.Logger getParentLogger() { return null; }
        @Override public <T> T unwrap(Class<T> iface) { throw new UnsupportedOperationException(); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }

    private interface Handler {
        Object handle(String method, Object[] args) throws Throwable;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> handler.handle(method.getName(), args));
    }

    private static Object defaultValue(String method) {
        return method.equals("isClosed") ? Boolean.FALSE : null;
    }
}
