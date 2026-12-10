package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

/** Handle to an account whose row is locked for the current transaction. */
public interface LockedAccountStatus {

    AccountStatus status();

    long version();

    /** Records the new status and version. Only the transition service may call this. */
    void recordTransition(AccountStatus nextStatus, long nextVersion);
}
