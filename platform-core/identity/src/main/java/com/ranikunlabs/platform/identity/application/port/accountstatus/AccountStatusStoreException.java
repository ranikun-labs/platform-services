package com.ranikunlabs.platform.identity.application.port.accountstatus;

/**
 * DynamoDB read, write, timeout, or throttling failure. Judgement paths treat it as fail-closed.
 * Callers must not substitute a cached or last-known value.
 */
public class AccountStatusStoreException extends RuntimeException {

    public AccountStatusStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
