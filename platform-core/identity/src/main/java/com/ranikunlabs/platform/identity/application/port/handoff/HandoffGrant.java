package com.ranikunlabs.platform.identity.application.port.handoff;

/**
 * Returned only to the caller. The raw nonce is handed to the browser flow once. {@code toString} masks it
 * so that logs do not carry it (contract §10.3).
 */
public record HandoffGrant(String nonce, long expiresAt) {

    @Override
    public String toString() {
        return "HandoffGrant[nonce=<redacted>, expiresAt=" + expiresAt + "]";
    }
}
