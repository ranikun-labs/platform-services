package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.UUID;

/**
 * Stored handoff item. The raw nonce is never part of this record.
 *
 * <p>{@code consentedAt} (N) and {@code clientId} (S) are stored for the OAuth Lambda's consume-time checks.
 * Their attribute format follows contract §17.2.b, which is not yet in force (#98 미발효 계약 의존).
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
        String purpose
) {
}
