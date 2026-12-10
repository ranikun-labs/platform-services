package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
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

    public AccountStatusReconciler(
            AccountStatusLedgerPort ledger,
            AccountStatusMirrorPort mirror,
            AccountStatusTransitionService transitions
    ) {
        this.ledger = Objects.requireNonNull(ledger);
        this.mirror = Objects.requireNonNull(mirror);
        this.transitions = Objects.requireNonNull(transitions);
    }

    public enum Outcome {
        IN_SYNC,
        /** Aurora is blocked and the mirror was ACTIVE or missing. The mirror was written as blocked. */
        REPAIRED_BLOCK,
        /** Aurora is ACTIVE and the mirror is blocked. No automatic unblock. Alert only. */
        ALERT_MIRROR_BLOCKED_AURORA_ACTIVE,
        /** Aurora is ACTIVE and the mirror was missing. A conditional create made it ACTIVE. */
        CREATED_ACTIVE,
        /** The account does not exist in Aurora. Nothing was written. */
        NOT_FOUND_IN_AURORA
    }

    public Outcome reconcile(UUID accountId) {
        Objects.requireNonNull(accountId);
        try {
            return ledger.withLockedAccount(accountId, locked -> {
                AccountStatus aurora = locked.status();
                long auroraVersion = locked.version();
                Optional<AccountStatusMirror> stored = mirror.read(accountId);
                boolean mirrorAllows = stored.isPresent() && AccountStatusRules.allowsAuthentication(stored.get().status());

                if (!AccountStatusRules.allowsAuthentication(aurora)) {
                    if (stored.isPresent() && !mirrorAllows) {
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
            });
        } catch (AccountStatusNotFoundException missing) {
            return Outcome.NOT_FOUND_IN_AURORA;
        }
    }
}
