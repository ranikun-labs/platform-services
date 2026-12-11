package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

/** Handle to an account whose row is locked for the current transaction. */
public interface LockedAccountStatus {

    AccountStatus status();

    long version();

    /** Records the new status and version. Only the transition service may call this. */
    void recordTransition(AccountStatus nextStatus, long nextVersion);

    /** Aurora Dev AI eligibility value: {@code GRANTED}, {@code REVOKED}, or {@code null} (none). */
    String devAiAccess();

    /**
     * Records the Dev AI eligibility value and the shared version (contract §3.10). The new version must be
     * greater than the current one. Only the Dev AI service may call this.
     */
    void recordDevAiAccess(String value, long nextVersion);
}
