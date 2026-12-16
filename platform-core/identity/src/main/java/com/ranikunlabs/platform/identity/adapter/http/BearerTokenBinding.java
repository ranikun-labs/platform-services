package com.ranikunlabs.platform.identity.adapter.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Turns the presented Bearer access token into the value the G4 consent token is bound to (RPL-447).
 *
 * <p>Only the lowercase hex SHA-256 of the raw token leaves this class. The raw token is never stored, logged, or
 * passed to the service. Because the binding is a hash of the access token itself, a Bearer refresh changes it, and a
 * consent token issued under the old Bearer is refused. The user then reopens the consent screen (fail-closed).
 */
final class BearerTokenBinding {

    private static final String PREFIX = "Bearer ";

    private BearerTokenBinding() {
    }

    /**
     * @param authorization the raw Authorization header value
     * @return lowercase hex SHA-256 of the Bearer token, or {@code null} when the header is absent or not a Bearer
     */
    static String sha256HexOf(String authorization) {
        if (authorization == null || !authorization.startsWith(PREFIX)) {
            return null;
        }
        String token = authorization.substring(PREFIX.length());
        if (token.isEmpty()) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
