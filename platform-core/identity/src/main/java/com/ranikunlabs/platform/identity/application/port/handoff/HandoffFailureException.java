package com.ranikunlabs.platform.identity.application.port.handoff;

/** A handoff request was refused. Each subclass has a fixed meaning so callers can map it safely. */
public class HandoffFailureException extends RuntimeException {

    public enum Reason {
        CONSENT_MISSING,
        INVALID_BINDING,
        INVALID_CLIENT,
        ACCOUNT_NOT_ACTIVE,
        /** Dev AI eligibility is not exactly GRANTED (contract §3.10). Absent, REVOKED, and other values are refused. */
        DEV_AI_NOT_GRANTED,
        NONCE_COLLISION
    }

    private final Reason reason;

    public HandoffFailureException(Reason reason) {
        super("Identity handoff refused: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
