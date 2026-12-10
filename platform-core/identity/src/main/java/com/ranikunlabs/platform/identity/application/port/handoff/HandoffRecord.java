package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.UUID;

/** Stored handoff item. The raw nonce is never part of this record. */
public record HandoffRecord(
        String nonceHash,
        UUID accountId,
        String bindingHash,
        long createdAt,
        long expiresAt,
        long ttl
) {
}
