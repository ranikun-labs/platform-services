package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

public class IllegalAccountStatusTransitionException extends RuntimeException {

    public IllegalAccountStatusTransitionException(AccountStatus from, AccountStatus to) {
        super("Account status transition is not allowed");
    }
}
