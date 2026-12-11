package com.ranikunlabs.platform.identity.application.port.accountstatus;

public class AccountStatusNotFoundException extends RuntimeException {

    public AccountStatusNotFoundException() {
        super("Identity account does not exist");
    }
}
