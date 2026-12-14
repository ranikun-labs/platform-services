package com.ranikunlabs.platform.identity.application.signup;

/**
 * A shared signup request was refused. The reason is a fixed category and carries no input value, so the
 * HTTP layer can map it without leaking which field differed (contract §3.11.3).
 */
public class SharedSignupException extends RuntimeException {

    public enum Reason {
        /** Malformed input. */
        INVALID_REQUEST,
        /** No row, or the caller cannot be shown a row. */
        NOT_FOUND,
        /** Different input, wrong state, stale generation or hash, or owner mismatch. */
        CONFLICT,
        /** The ticket is expired by {@code at + delta}. */
        EXPIRED,
        /** Storage failed or the outcome is unknown. Nothing is reported as success. */
        UNAVAILABLE
    }

    private final Reason reason;

    public SharedSignupException(Reason reason) {
        super("Shared signup refused: " + reason);
        this.reason = reason;
    }

    public SharedSignupException(Reason reason, Throwable cause) {
        super("Shared signup refused: " + reason, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
