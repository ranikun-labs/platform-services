package com.ranikunlabs.platform.identity.application.port.accountstatus;

/** The conditional mirror write kept failing its condition up to the attempt limit. */
public class AccountStatusMirrorConflictException extends RuntimeException {

    public AccountStatusMirrorConflictException(int attempts) {
        super("Account status mirror write kept conflicting after " + attempts + " attempts");
    }
}
