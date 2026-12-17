package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.Objects;
import java.util.UUID;

/**
 * Verifies and consumes the one-time consent confirmation token (contract §10.2 G4, RPL-447).
 *
 * <p>The token is issued by {@link ConsentConfirmTokenIssuePort} when the consent screen is shown. Consumption is
 * atomic: a token is returned as {@link Outcome#CONSUMED} at most once, even under concurrent requests. A store
 * failure is reported as {@link ConsentConfirmTokenStoreUnavailableException} and never as a successful consume.
 * The default {@link #DENY_ALL} refuses every token (fail-closed) when no adapter is wired.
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

    /** Refuses every token. The default when no store adapter is wired (fail-closed). */
    ConsentConfirmTokenPort DENY_ALL = claim -> Outcome.INVALID;

    /**
     * @throws ConsentConfirmTokenStoreUnavailableException when the store cannot be read; nothing is consumed as a result
     */
    Outcome consume(Claim claim);

    /**
     * The values the token must be bound to. {@code rawToken} is a secret and is masked in {@code toString}.
     * {@code bearerSha256} is the SHA-256 hex of the Bearer access token presented with this request (RPL-447).
     * A refreshed access token has a different hash, so a token issued before the refresh is refused.
     */
    record Claim(String rawToken, UUID accountId, String clientId, String interactionUid, String bearerSha256, String scope) {

        public Claim {
            Objects.requireNonNull(rawToken, "rawToken");
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(interactionUid, "interactionUid");
            Objects.requireNonNull(bearerSha256, "bearerSha256");
            Objects.requireNonNull(scope, "scope");
        }

        @Override
        public String toString() {
            return "Claim[rawToken=<redacted>, clientId=" + clientId + ", interaction=<bound>]";
        }
    }
}
