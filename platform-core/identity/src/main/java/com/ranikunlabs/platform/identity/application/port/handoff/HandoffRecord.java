package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.Objects;
import java.util.UUID;

/**
 * Stored handoff item. The raw nonce is never part of this record.
 *
 * <p>{@code consentedAt} (N) and {@code clientId} (S) are stored for the OAuth Lambda's consume-time checks.
 * Their attribute format follows contract §17.2.b, which is not yet in force (#98 미발효 계약 의존).
 *
 * <p>{@code purpose} is always recorded (contract §10.2.b, §17.2.b). The purpose-specific fields are never mixed:
 * {@code login_bridge} carries {@code consentedAt} and no disconnect fields; {@code disconnect} carries
 * {@code disconnectKey} and {@code interactionUid} and never {@code consentedAt}, because a disconnect does not
 * create consent. For {@code disconnect}, {@code consentedAt} is 0 and the adapter does not write it.
 */
public record HandoffRecord(
        String nonceHash,
        UUID accountId,
        String bindingHash,
        long createdAt,
        long expiresAt,
        long ttl,
        long consentedAt,
        String clientId,
        String purpose,
        String disconnectKey,
        String interactionUid,
        String scope
) {

    /** Attribute values of {@code purpose}. {@code beta_signup} is reserved and unused (contract §3.11.7). */
    public static final String PURPOSE_LOGIN_BRIDGE = "login_bridge";
    public static final String PURPOSE_DISCONNECT = "disconnect";

    public HandoffRecord {
        Objects.requireNonNull(purpose, "purpose");
        switch (purpose) {
            case PURPOSE_LOGIN_BRIDGE -> {
                // interactionUid is stored only for the OAuth side to check. Core never uses it for authorization.
                if (disconnectKey != null) {
                    throw new IllegalArgumentException("login_bridge carries no disconnectKey");
                }
                // The G5 canonical scope the user saw and consented to (contract §17.2.b). The OAuth side compares it with the interaction.
                if (scope == null || !com.ranikunlabs.platform.identity.core.DevAiScope.isCanonical(scope)) {
                    throw new IllegalArgumentException("login_bridge carries a canonical scope");
                }
            }
            case PURPOSE_DISCONNECT -> {
                if (scope != null) {
                    throw new IllegalArgumentException("disconnect carries no scope");
                }
                if (consentedAt != 0L || disconnectKey == null || interactionUid == null) {
                    throw new IllegalArgumentException("disconnect carries disconnect fields and no consentedAt");
                }
            }
            default -> throw new IllegalArgumentException("unknown purpose: " + purpose);
        }
    }

    /**
     * Login bridge handoff (contract §10.2 G1/G2). {@code interactionUid} is the OAuth interaction the browser
     * started. Core only stores it; the OAuth Lambda checks it at consume time (contract §10.2 콜백 (b)).
     */
    public static HandoffRecord loginBridge(String nonceHash, UUID accountId, String bindingHash, long createdAt,
                                            long expiresAt, long ttl, long consentedAt, String clientId,
                                            String interactionUid, String scope) {
        return new HandoffRecord(nonceHash, accountId, bindingHash, createdAt, expiresAt, ttl, consentedAt,
                clientId, PURPOSE_LOGIN_BRIDGE, null, interactionUid, scope);
    }

    public static HandoffRecord disconnect(String nonceHash, UUID accountId, String bindingHash, long createdAt,
                                           long expiresAt, long ttl, String clientId, String disconnectKey,
                                           String interactionUid) {
        return new HandoffRecord(nonceHash, accountId, bindingHash, createdAt, expiresAt, ttl, 0L,
                clientId, PURPOSE_DISCONNECT, disconnectKey, interactionUid, null);
    }

    @Override
    public String toString() {
        return "HandoffRecord[purpose=" + purpose + ", redacted]";
    }
}
