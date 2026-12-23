package com.ranikunlabs.platform.identity.application.port.accountstatus;

/**
 * DynamoDB read, write, timeout, or throttling failure. Judgement paths treat it as fail-closed.
 * Callers must not substitute a cached or last-known value.
 */
public class AccountStatusStoreException extends RuntimeException {

    /** Fixed cause code for operators. It never carries an identifier or a stored value. */
    public enum Reason {
        /** The email index key could not be loaded. */
        KEY,
        /** The account-status table could not be read. */
        STATUS_TABLE,
        /** The Identity table could not be read or written. */
        IDENTITY_TABLE,
        /** An item exists but its content cannot be used. */
        MALFORMED_ITEM,
        /** The caller did not classify the failure. */
        UNSPECIFIED
    }

    private final Reason reason;

    public AccountStatusStoreException(String message, Throwable cause) {
        this(Reason.UNSPECIFIED, message, cause);
    }

    public AccountStatusStoreException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
