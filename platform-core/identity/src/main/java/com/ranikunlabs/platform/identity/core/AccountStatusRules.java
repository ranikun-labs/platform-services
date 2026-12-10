package com.ranikunlabs.platform.identity.core;

/**
 * Pure account-status rules shared by the Aurora ledger and the DynamoDB mirror.
 *
 * <p>Contract platform-v2-auth-contract §3.3: only {@code ACTIVE} allows authentication, and only
 * {@code ACTIVE -> SUSPENDED} and {@code SUSPENDED -> ACTIVE} are open transitions.
 */
public final class AccountStatusRules {

    private AccountStatusRules() {
    }

    /** Exactly {@code ACTIVE} is allowed. Null, other values, and absent state are denied. */
    public static boolean allowsAuthentication(AccountStatus status) {
        return status == AccountStatus.ACTIVE;
    }

    public static boolean isAllowedTransition(AccountStatus from, AccountStatus to) {
        if (from == null || to == null) {
            return false;
        }
        return (from == AccountStatus.ACTIVE && to == AccountStatus.SUSPENDED)
                || (from == AccountStatus.SUSPENDED && to == AccountStatus.ACTIVE);
    }
}
