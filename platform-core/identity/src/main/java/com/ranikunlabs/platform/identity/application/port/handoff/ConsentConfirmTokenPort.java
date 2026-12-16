package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.Objects;
import java.util.UUID;

/**
 * Verifies and consumes the one-time consent confirmation token (contract §10.2 G4, RPL-447).
 *
 * <p>The token is issued when the Identity consent screen is shown. That issuance path and its storage are not
 * defined by the contract yet, so no production adapter is wired here. The default {@link #DENY_ALL} refuses every
 * token, so the confirm route can never produce a handoff until a real adapter is added (fail-closed).
 */
public interface ConsentConfirmTokenPort {

    enum Outcome {
        /** The token matched, was unexpired and unused, and is now consumed (single use). */
        CONSUMED,
        /** Absent, mismatched, bound to another session, interaction, or client, or already used. */
        INVALID,
        /** The token existed but its 300-second lifetime has passed. */
        EXPIRED
    }

    /** Refuses every token. The production default until the G4 issuance path is defined by the contract. */
    ConsentConfirmTokenPort DENY_ALL = claim -> Outcome.INVALID;

    Outcome consume(Claim claim);

    /** The values the token must be bound to. {@code rawToken} is a secret and is masked in {@code toString}. */
    record Claim(String rawToken, UUID accountId, String clientId, String interactionUid) {

        public Claim {
            Objects.requireNonNull(rawToken, "rawToken");
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(interactionUid, "interactionUid");
        }

        @Override
        public String toString() {
            return "Claim[rawToken=<redacted>, clientId=" + clientId + ", interaction=<bound>]";
        }
    }
}
