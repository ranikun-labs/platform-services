package com.ranikunlabs.platform.identity.application.port.signup;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One {@code shared_signup} row (contract §3.11.2). {@code ticketHash} and {@code ownerHmac} are hashes,
 * never raw values. {@code accountId} is null until the signup starts.
 */
public record SharedSignupRecord(
        String applicationId,
        UUID accountId,
        State state,
        int generation,
        String ticketHash,
        Instant ticketExpiresAt,
        String ownerHmac
) {

    public enum State { NOT_STARTED, IN_PROGRESS, COMPLETED }

    public SharedSignupRecord {
        Objects.requireNonNull(applicationId);
        Objects.requireNonNull(state);
        Objects.requireNonNull(ticketHash);
        Objects.requireNonNull(ticketExpiresAt);
        Objects.requireNonNull(ownerHmac);
        if ((state == State.NOT_STARTED) != (accountId == null)) {
            throw new IllegalArgumentException("accountId is present exactly when the signup has started");
        }
    }

    @Override
    public String toString() {
        return "SharedSignupRecord[state=" + state + ", generation=" + generation + ", redacted]";
    }
}
