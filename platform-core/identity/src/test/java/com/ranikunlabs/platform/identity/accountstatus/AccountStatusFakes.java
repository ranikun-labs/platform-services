package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** In-memory stand-ins that emulate the Aurora row lock and the DynamoDB condition semantics. */
final class AccountStatusFakes {

    private AccountStatusFakes() {
    }

    static final class Row {
        AccountStatus status;
        long version;
        String devAiAccess;

        Row(AccountStatus status, long version) {
            this.status = status;
            this.version = version;
        }

        Row copy() {
            Row copy = new Row(status, version);
            copy.devAiAccess = devAiAccess;
            return copy;
        }
    }

    /** Work runs on a copy; the copy is stored only when the work returns and the commit is not failed. */
    static final class FakeLedger implements AccountStatusLedgerPort {
        final Map<UUID, Row> rows = new HashMap<>();
        boolean failCommitOnce;
        /** Counts Aurora transitions (recordTransition calls). A T50 recovery never calls it. */
        final java.util.concurrent.atomic.AtomicInteger transitions = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public synchronized <T> T withLockedAccount(UUID accountId, Function<LockedAccountStatus, T> work) {
            Row row = rows.get(accountId);
            if (row == null) {
                throw new AccountStatusNotFoundException();
            }
            Row working = row.copy();
            T result = work.apply(new LockedAccountStatus() {
                @Override
                public AccountStatus status() {
                    return working.status;
                }

                @Override
                public long version() {
                    return working.version;
                }

                @Override
                public void recordTransition(AccountStatus nextStatus, long nextVersion) {
                    transitions.incrementAndGet();
                    working.status = nextStatus;
                    working.version = nextVersion;
                }

                @Override
                public String devAiAccess() {
                    return working.devAiAccess;
                }

                @Override
                public void recordDevAiAccess(String value, long nextVersion) {
                    if (nextVersion <= working.version) {
                        throw new IllegalStateException("version must increase");
                    }
                    working.devAiAccess = value;
                    working.version = nextVersion;
                }
            });
            if (failCommitOnce) {
                failCommitOnce = false;
                throw new IllegalStateException("simulated Aurora commit failure");
            }
            rows.put(accountId, working);
            return result;
        }
    }

    /** Mirrors DynamoDB conditional semantics. Fault injection covers reads, writes, and forced conflicts. */
    static final class FakeMirror implements AccountStatusMirrorPort {
        final Map<UUID, AccountStatusMirror> items = new HashMap<>();
        final List<String> writes = new ArrayList<>();
        int forcedConflicts;
        boolean failRead;
        boolean failWrite;

        @Override
        public synchronized Optional<AccountStatusMirror> read(UUID accountId) {
            if (failRead) {
                throw new AccountStatusStoreException("simulated read failure", null);
            }
            return Optional.ofNullable(items.get(accountId));
        }

        @Override
        public synchronized boolean createIfAbsent(UUID accountId, AccountStatusMirror next) {
            writes.add("create");
            checkWrite();
            if (forcedConflicts > 0) {
                forcedConflicts--;
                return false;
            }
            if (items.containsKey(accountId)) {
                return false;
            }
            items.put(accountId, next);
            return true;
        }

        @Override
        public synchronized boolean replaceIfUnchanged(UUID accountId, AccountStatusMirror expected, AccountStatusMirror next) {
            writes.add("replace");
            checkWrite();
            if (forcedConflicts > 0) {
                forcedConflicts--;
                return false;
            }
            AccountStatusMirror stored = items.get(accountId);
            if (stored == null || stored.version() != expected.version()
                    || !same(stored.revokedAfter(), expected.revokedAfter())
                    || !same(stored.mcpRevokedAfter(), expected.mcpRevokedAfter())) {
                return false;
            }
            // DynamoDB SET leaves attributes it does not name (devAiAccess) untouched unless the writer sets it.
            String devAi = next.devAiAccess() != null ? next.devAiAccess() : stored.devAiAccess();
            items.put(accountId, new AccountStatusMirror(
                    next.status(), next.version(), next.revokedAfter(), next.mcpRevokedAfter(), devAi));
            return true;
        }

        @Override
        public synchronized boolean replaceDevAiIfUnchanged(
                UUID accountId, AccountStatusMirror expected, String nextDevAiAccess, long nextVersion, Long nextMcpRevokedAfter) {
            writes.add("devai");
            checkWrite();
            if (forcedConflicts > 0) {
                forcedConflicts--;
                return false;
            }
            AccountStatusMirror stored = items.get(accountId);
            if (stored == null || stored.version() != expected.version() || stored.status() != expected.status()
                    || !same(stored.revokedAfter(), expected.revokedAfter())
                    || !same(stored.mcpRevokedAfter(), expected.mcpRevokedAfter())) {
                return false;
            }
            Long mra = nextMcpRevokedAfter == null ? stored.mcpRevokedAfter() : nextMcpRevokedAfter;
            items.put(accountId, new AccountStatusMirror(
                    stored.status(), nextVersion, stored.revokedAfter(), mra, nextDevAiAccess));
            return true;
        }

        @Override
        public synchronized boolean activateIfSuspended(UUID accountId, long readVersion, long nextVersion) {
            writes.add("activate");
            checkWrite();
            AccountStatusMirror stored = items.get(accountId);
            if (stored == null || stored.status() != AccountStatus.SUSPENDED || stored.version() != readVersion) {
                return false;
            }
            items.put(accountId, new AccountStatusMirror(
                    AccountStatus.ACTIVE, nextVersion, stored.revokedAfter(), stored.mcpRevokedAfter(), stored.devAiAccess()));
            return true;
        }

        private void checkWrite() {
            if (failWrite) {
                throw new AccountStatusStoreException("simulated write failure", null);
            }
        }

        private static boolean same(Long a, Long b) {
            return a == null ? b == null : a.equals(b);
        }
    }

    /** Keeps every audit record in order so tests can check what was written. */
    static final class FakeAudit implements com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort {
        final java.util.List<String> records = new ArrayList<>();
        final java.util.List<String> operators = new ArrayList<>();

        @Override
        public void record(String operation, UUID accountId, String outcome, String operator) {
            records.add(operation + ":" + outcome);
            operators.add(operator);
        }
    }

    static final class FakeSessions implements TokenSessionPort {
        int deleteForAccountCalls;

        @Override
        public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<RefreshSession> findByToken(String rawToken) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteForAccount(UUID accountId) {
            deleteForAccountCalls++;
        }

        @Override
        public void delete(RefreshSession session) {
            throw new UnsupportedOperationException();
        }
    }
}
