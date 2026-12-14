package com.ranikunlabs.platform.identity.application.port.signup;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Aurora-side store for {@code shared_signup} (contract §3.11). Every method commits before it returns, so a
 * returned value is always a committed fact. Storage failures surface as runtime exceptions and never as a
 * success value (fail-closed).
 */
public interface SharedSignupStore {

    /** Inserts the row only when {@code application_id} is absent. Returns {@code false} on conflict. */
    boolean insertIfAbsent(SharedSignupRecord record);

    Optional<SharedSignupRecord> find(String applicationId);

    /**
     * {@code UPDATE ... SET generation = generation + 1 ... WHERE state = 'NOT_STARTED' AND generation = :g
     * AND owner_hmac = :o} (contract §3.11.4). Returns {@code true} only when exactly one row changed.
     */
    boolean reissue(String applicationId, int expectedGeneration, String ownerHmac,
                    String newTicketHash, Instant newTicketExpiresAt);

    /** Contains personal data and a password. {@code toString} is redacted. */
    record StartCommand(
            String applicationId,
            int generation,
            String ticketHash,
            String ownerHmac,
            Instant at,
            long deltaSeconds,
            String email,
            String loginId,
            String rawPassword
    ) {
        @Override
        public String toString() {
            return "StartCommand[redacted]";
        }
    }

    enum StartOutcome {
        /** This call won the conditional update and created the INACTIVE account. */
        STARTED,
        /** The same request was already started. The same account is returned (idempotent retry). */
        IN_PROGRESS,
        /** The same request already finished. */
        COMPLETED,
        /** No row, or the row belongs to nobody who called. */
        NOT_FOUND,
        /** The ticket generation matches but it is expired by {@code at + delta}. */
        EXPIRED,
        /** Different input, stale generation or hash, owner mismatch, or the login id is taken. */
        CONFLICT
    }

    record StartResult(StartOutcome outcome, UUID accountId) {
    }

    /**
     * One conditional update claims the row; the INACTIVE account and credential are created in the same
     * transaction (contract §3.11.3). A zero-row update writes nothing and re-reads to classify a retry.
     */
    StartResult start(StartCommand command);

    enum CompleteOutcome { COMPLETED, NOT_STARTED, NOT_FOUND }

    record CompleteResult(CompleteOutcome outcome, UUID accountId) {
    }

    /**
     * IN_PROGRESS to COMPLETED together with the existing INACTIVE to ACTIVE account transition in one
     * transaction (contract §3.11.5). Idempotent for an already COMPLETED row. Never touches Dev AI access.
     */
    CompleteResult complete(String applicationId);
}
