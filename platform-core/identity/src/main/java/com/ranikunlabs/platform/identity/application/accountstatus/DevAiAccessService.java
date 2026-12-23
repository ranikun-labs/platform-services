package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Grants and revokes Dev AI eligibility (contract §3.10, O-18). Other writers of
 * {@code devAiAccess} are the reconciler's revoke direction and the Dev AI Open Beta signup transactions
 * (email verification, new Google account), which only fill an empty value (RPL-446).
 *
 * <p>Grant is two phases. Phase 1 writes Aurora {@code GRANTED} under the account lock. Phase 2 writes the
 * mirror copy outside the lock with conditions on version and status. A failed phase 2 is not retried. It
 * is reported as an alert, and reconciliation or a grant re-run closes it.
 *
 * <p>Revoke writes the mirror first with a conditional write, then commits Aurora under the lock. If the mirror
 * write fails, Aurora is not committed. A failed revoke is never reported as success.
 *
 * <p>Account block and unblock never read or write {@code devAiAccess} (contract §3.10 condition f).
 */
public class DevAiAccessService {

    public static final String GRANTED = "GRANTED";
    public static final String REVOKED = "REVOKED";

    private static final Pattern OPERATOR_ARN = Pattern.compile(
            "arn:aws[a-z-]*:[a-z0-9-]+:[a-z0-9-]*:[0-9]{12}:[A-Za-z0-9_+=,.@/:-]{1,512}");

    public enum GrantResult {
        /** Both Aurora and the mirror are {@code GRANTED}, written by this call. */
        COMPLETED,
        /** Both sides already {@code GRANTED}. Nothing was written and the version did not move (contract §3.10 I3). */
        NO_OP,
        /** Premise failed (not ACTIVE, no mirror row, or an unfinished revoke is in the mirror). Nothing was written. */
        REFUSED,
        /**
         * The mirror is {@code GRANTED} but Aurora is not (contract §3.10 mismatch). A grant does not turn this into
         * a normal grant, so nothing was written. The operator must resolve the mismatch first (RPL-447).
         */
        REFUSED_MIRROR_ONLY_GRANTED,
        /** Aurora is {@code GRANTED}, but the phase-2 mirror write did not hold. Alert only, no retry. */
        ALERT_MIRROR_NOT_GRANTED
    }

    public enum RevokeResult {
        /** The mirror and Aurora were both written as {@code REVOKED}. */
        COMPLETED,
        /** The mirror row was missing. Only Aurora was written (contract §3.10 "회수 시 행 없음"). */
        AURORA_ONLY,
        /** Both sides already had the target value. Nothing was written (I3). */
        NO_OP
    }

    private final AccountStatusLedgerPort ledger;
    private final AccountStatusMirrorPort mirror;
    private final Clock clock;
    private final long clockSkewSeconds;
    private final DevAiAuditPort audit;

    public DevAiAccessService(
            AccountStatusLedgerPort ledger,
            AccountStatusMirrorPort mirror,
            Clock clock,
            long clockSkewSeconds,
            DevAiAuditPort audit
    ) {
        if (clockSkewSeconds < 0) {
            throw new IllegalArgumentException("clockSkewSeconds must not be negative");
        }
        this.ledger = Objects.requireNonNull(ledger);
        this.mirror = Objects.requireNonNull(mirror);
        this.clock = Objects.requireNonNull(clock);
        this.clockSkewSeconds = clockSkewSeconds;
        this.audit = Objects.requireNonNull(audit);
    }

    /** Audit record for a reconciler revoke. Called by the reconciler after its commit succeeds. */
    public void auditReconcileRevoke(UUID accountId) {
        audit.record("RECONCILE_REVOKE", accountId, "COMPLETED", null);
    }

    private void audit(String operation, UUID accountId, String outcome) {
        audit.record(operation, accountId, outcome, null);
    }

    private void audit(String operation, UUID accountId, String outcome, String operator) {
        audit.record(operation, accountId, outcome, operator);
    }

    /**
     * Operator principal check for the grant audit line. Accepts an AWS ARN made of safe characters only, so that a
     * value copied into the log cannot inject line breaks or fields. The check is only a format check. The caller is
     * responsible for verifying the principal (for example with STS GetCallerIdentity) and for an allowlist.
     */
    public static boolean isValidOperator(String operator) {
        return operator != null && OPERATOR_ARN.matcher(operator).matches();
    }

    /**
     * Result of phase 1, returned out of the lock. A non-null {@code stop} means phase 1 ended without a grant write
     * (REFUSED, REFUSED_MIRROR_ONLY_GRANTED, or NO_OP). Otherwise Aurora was written and phase 2 uses the snapshot.
     */
    private record Pending(GrantResult stop, AccountStatusMirror snapshot, long newVersion) {

        static Pending stop(GrantResult result) {
            return new Pending(result, null, 0L);
        }

        static Pending proceed(AccountStatusMirror snapshot, long newVersion) {
            return new Pending(null, snapshot, newVersion);
        }
    }

    /**
     * Grants Dev AI eligibility on behalf of a verified operator. The operator is validated before any read or
     * write, so an invalid operator cannot produce an unaudited change.
     *
     * <p>{@code COMPLETED} and {@code NO_OP} are the only results that mean both sides are {@code GRANTED}.
     * {@code ALERT_MIRROR_NOT_GRANTED} means Aurora is {@code GRANTED} but the mirror is not confirmed. Storage
     * failures in phase 1 are thrown and audited as {@code FAILED}. Storage failures in phase 2 are reported as
     * the alert, never as {@code COMPLETED}.
     */
    public GrantResult grant(UUID accountId, String operator) {
        Objects.requireNonNull(accountId);
        if (!isValidOperator(operator)) {
            throw new IllegalArgumentException("operator must be a verified principal ARN");
        }
        Pending pending;
        try {
            pending = grantInLedger(accountId);
        } catch (RuntimeException failure) {
            audit("GRANT", accountId, "FAILED", operator);
            throw failure;
        }
        if (pending.stop() != null) {
            audit("GRANT", accountId, pending.stop().name(), operator);
            return pending.stop();
        }
        // Phase 2, outside the lock. Not retried: a failed condition or a storage failure is left to
        // reconciliation and reported as an alert. Aurora stays GRANTED; the result never says COMPLETED here.
        boolean written;
        try {
            written = mirror.replaceDevAiIfUnchanged(
                    accountId, pending.snapshot(), GRANTED, pending.newVersion(), null);
        } catch (AccountStatusStoreException storageFailure) {
            written = false;
        }
        GrantResult result = written ? GrantResult.COMPLETED : GrantResult.ALERT_MIRROR_NOT_GRANTED;
        audit("GRANT", accountId, result.name(), operator);
        return result;
    }

    private Pending grantInLedger(UUID accountId) {
        return ledger.withLockedAccount(accountId, locked -> {
            if (locked.status() != AccountStatus.ACTIVE) {
                return Pending.stop(GrantResult.REFUSED);
            }
            Optional<AccountStatusMirror> stored = mirror.read(accountId);
            if (stored.isEmpty() || stored.get().status() != AccountStatus.ACTIVE) {
                return Pending.stop(GrantResult.REFUSED);
            }
            AccountStatusMirror snapshot = stored.get();
            if (GRANTED.equals(locked.devAiAccess()) && snapshot.devAiGranted()) {
                // I3: both sides already hold the target value. No write, no version change.
                return Pending.stop(GrantResult.NO_OP);
            }
            if (!GRANTED.equals(locked.devAiAccess()) && snapshot.devAiGranted()) {
                // State mismatch: the mirror is GRANTED but Aurora is not. Refuse without writing either side, so that a
                // grant never turns a partial state into a normal GRANTED (RPL-447). Resolve it by an explicit review.
                return Pending.stop(GrantResult.REFUSED_MIRROR_ONLY_GRANTED);
            }
            if (REVOKED.equals(snapshot.devAiAccess()) && snapshot.version() > locked.version()) {
                // Unfinished revoke (contract §3.10 I4). A grant must not reverse it (DEC-127).
                return Pending.stop(GrantResult.REFUSED);
            }
            long newVersion = Math.max(locked.version(), snapshot.version()) + 1;
            locked.recordDevAiAccess(GRANTED, newVersion);
            return Pending.proceed(snapshot, newVersion);
        });
    }

    /**
     * Revokes Dev AI eligibility. Any failure is thrown, and no success is returned.
     *
     * @throws AccountStatusMirrorConflictException when the conditional mirror write keeps failing
     * @throws com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException
     *         when storage fails. Aurora is not committed in that case.
     */
    public RevokeResult revoke(UUID accountId) {
        Objects.requireNonNull(accountId);
        RevokeResult result;
        try {
            result = revokeInLedger(accountId);
        } catch (RuntimeException failure) {
            audit("REVOKE", accountId, "FAILED");
            throw failure;
        }
        audit("REVOKE", accountId, result.name());
        return result;
    }

    private RevokeResult revokeInLedger(UUID accountId) {
        return ledger.withLockedAccount(accountId, locked -> {
            Optional<AccountStatusMirror> stored = mirror.read(accountId);
            if (stored.isEmpty()) {
                if (REVOKED.equals(locked.devAiAccess())) {
                    return RevokeResult.NO_OP;
                }
                // No mirror row: the decision already denies. Do not write DynamoDB.
                locked.recordDevAiAccess(REVOKED, locked.version() + 1);
                return RevokeResult.AURORA_ONLY;
            }
            AccountStatusMirror snapshot = stored.get();
            if (REVOKED.equals(locked.devAiAccess()) && REVOKED.equals(snapshot.devAiAccess())) {
                return RevokeResult.NO_OP;
            }
            if (REVOKED.equals(snapshot.devAiAccess()) && snapshot.version() > locked.version()) {
                // I4: step 1 already succeeded in an earlier attempt. Finish Aurora only, keeping the mirror version.
                locked.recordDevAiAccess(REVOKED, snapshot.version());
                return RevokeResult.COMPLETED;
            }
            writeRevokeToMirror(accountId, locked, snapshot);
            return RevokeResult.COMPLETED;
        });
    }

    /**
     * Reconciler revoke direction (contract §3.10 I5 case 1). Used when Aurora is not {@code GRANTED} and the mirror
     * still is. Runs inside the caller's account lock. The version is not compared.
     */
    void revokeForReconciliation(UUID accountId, LockedAccountStatus locked, AccountStatusMirror snapshot) {
        writeRevokeToMirror(accountId, locked, snapshot);
    }

    /**
     * Conditional mirror write for revoke (I1, I2, I5). Retries the condition by re-reading the mirror while the
     * account lock is still held. Aurora is recorded only after the mirror write succeeds.
     */
    private void writeRevokeToMirror(UUID accountId, LockedAccountStatus locked, AccountStatusMirror first) {
        AccountStatusMirror snapshot = first;
        for (int attempt = 1; attempt <= AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS; attempt++) {
            long newVersion = Math.max(locked.version(), snapshot.version()) + 1;
            long target = clock.instant().getEpochSecond() + clockSkewSeconds;
            long mcpRevokedAfter = Math.max(orZero(snapshot.mcpRevokedAfter()), target);
            if (mirror.replaceDevAiIfUnchanged(accountId, snapshot, REVOKED, newVersion, mcpRevokedAfter)) {
                locked.recordDevAiAccess(REVOKED, newVersion);
                return;
            }
            Optional<AccountStatusMirror> reread = mirror.read(accountId);
            if (reread.isEmpty()) {
                throw new AccountStatusMirrorConflictException(attempt);
            }
            snapshot = reread.get();
        }
        throw new AccountStatusMirrorConflictException(AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS);
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }
}
