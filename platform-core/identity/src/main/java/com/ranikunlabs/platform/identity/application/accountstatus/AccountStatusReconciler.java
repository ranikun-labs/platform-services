package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatusRules;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Compares Aurora (source of truth) with the DynamoDB mirror for the given accounts (contract §3.6).
 *
 * <p>This class is a method only. It has no scheduler and no scan, and it is not enabled by any
 * scheduled trigger (O-4 is open). It never clears a block automatically. Aurora-active with a blocked
 * mirror is reported as an alert.
 */
public class AccountStatusReconciler {

    private final AccountStatusLedgerPort ledger;
    private final AccountStatusMirrorPort mirror;
    private final AccountStatusTransitionService transitions;
    private final DevAiAccessService devAi;

    public AccountStatusReconciler(
            AccountStatusLedgerPort ledger,
            AccountStatusMirrorPort mirror,
            AccountStatusTransitionService transitions,
            DevAiAccessService devAi
    ) {
        this.ledger = Objects.requireNonNull(ledger);
        this.mirror = Objects.requireNonNull(mirror);
        this.transitions = Objects.requireNonNull(transitions);
        this.devAi = Objects.requireNonNull(devAi);
    }

    public enum Outcome {
        IN_SYNC,
        /** Aurora is blocked and the mirror was ACTIVE, missing, or a different blocked status. The mirror was rewritten. */
        REPAIRED_BLOCK,
        /** Aurora is ACTIVE and the mirror is blocked. No automatic unblock. Alert only. */
        ALERT_MIRROR_BLOCKED_AURORA_ACTIVE,
        /** Aurora is ACTIVE and the mirror was missing. A conditional create made it ACTIVE. */
        CREATED_ACTIVE,
        /** The mirror granted Dev AI but Aurora does not. The mirror was revoked (contract §3.10 I5, block direction). */
        REVOKED_DEV_AI,
        /**
         * Aurora grants Dev AI but the mirror does not. Alert only (contract §3.10 M1, opening direction). The
         * mirror is never set to GRANTED here. The grant API re-run closes it.
         */
        ALERT_DEV_AI_OPEN_DIRECTION,
        /** The account does not exist in Aurora. Nothing was written. */
        NOT_FOUND_IN_AURORA,
        /** Aurora is INACTIVE (sign-up pending) and no mirror row exists. Nothing was written (contract O-6 (a)). */
        SKIPPED_INACTIVE_WITHOUT_MIRROR
    }

    public Outcome reconcile(UUID accountId) {
        Objects.requireNonNull(accountId);
        // Set inside the lock when a dev AI revoke was committed. Audited after the commit succeeds.
        boolean[] revokedDevAi = {false};
        try {
            Outcome outcome = ledger.withLockedAccount(accountId, locked -> {
                Optional<AccountStatusMirror> beforeDevAi = mirror.read(accountId);
                if (beforeDevAi.isPresent() && beforeDevAi.get().devAiGranted()
                        && !DevAiAccessService.GRANTED.equals(locked.devAiAccess())) {
                    // Block direction: revoke regardless of version. Otherwise a restored mirror keeps the grant.
                    devAi.revokeForReconciliation(accountId, locked, beforeDevAi.get());
                    revokedDevAi[0] = true;
                }

                Outcome account = reconcileAccountStatus(accountId, locked);
                if (account != Outcome.IN_SYNC) {
                    return account;
                }
                if (revokedDevAi[0]) {
                    return Outcome.REVOKED_DEV_AI;
                }
                boolean mirrorGranted = mirror.read(accountId).map(AccountStatusMirror::devAiGranted).orElse(false);
                if (DevAiAccessService.GRANTED.equals(locked.devAiAccess()) && !mirrorGranted) {
                    return Outcome.ALERT_DEV_AI_OPEN_DIRECTION;
                }
                return Outcome.IN_SYNC;
            });
            if (revokedDevAi[0]) {
                devAi.auditReconcileRevoke(accountId);
            }
            return outcome;
        } catch (AccountStatusNotFoundException missing) {
            return Outcome.NOT_FOUND_IN_AURORA;
        }
    }

    private Outcome reconcileAccountStatus(UUID accountId, LockedAccountStatus locked) {
        AccountStatus aurora = locked.status();
        long auroraVersion = locked.version();
        Optional<AccountStatusMirror> stored = mirror.read(accountId);
        boolean mirrorAllows = stored.isPresent() && AccountStatusRules.allowsAuthentication(stored.get().status());

        if (!AccountStatusRules.allowsAuthentication(aurora)) {
            if (aurora == AccountStatus.INACTIVE) {
                // O-6 (a): a missing row is never created for INACTIVE. O-6 (b): an existing row is always rewritten
                // at I1 newV, without the in-sync shortcut below.
                if (stored.isEmpty()) {
                    return Outcome.SKIPPED_INACTIVE_WITHOUT_MIRROR;
                }
                transitions.writeBlockToMirror(accountId, aurora, auroraVersion, true, "REVOKED");
                return Outcome.REPAIRED_BLOCK;
            }
            // A blocked mirror counts as in sync only when its status matches Aurora (SUSPENDED or WITHDRAWN)
            // and both markers are present. Otherwise the block is rewritten. Markers are never lowered.
            if (stored.isPresent() && !mirrorAllows && stored.get().status() == aurora
                    && stored.get().revokedAfter() != null && stored.get().mcpRevokedAfter() != null) {
                return Outcome.IN_SYNC;
            }
            transitions.writeBlockToMirror(accountId, aurora, auroraVersion, false);
            return Outcome.REPAIRED_BLOCK;
        }
        if (stored.isEmpty()) {
            AccountStatusMirror active = new AccountStatusMirror(AccountStatus.ACTIVE, auroraVersion, null, null);
            return mirror.createIfAbsent(accountId, active) ? Outcome.CREATED_ACTIVE : Outcome.IN_SYNC;
        }
        if (!mirrorAllows) {
            return Outcome.ALERT_MIRROR_BLOCKED_AURORA_ACTIVE;
        }
        return Outcome.IN_SYNC;
    }
}
