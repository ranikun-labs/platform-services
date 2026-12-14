package com.ranikunlabs.platform.identity.adapter.http;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * Verifies the Beta service's own {@code X-Service-Id} / {@code X-Service-Secret} pair for the internal shared
 * signup endpoints (contract §3.11.9 D-2, RPL-464). It follows the existing internal service credential pattern
 * (fixed-length digests compared with {@link MessageDigest#isEqual}) and adds one dedicated secret so that the
 * Beta credential can reach only the shared signup endpoints and nothing else.
 *
 * <p>The secret never appears in logs, exceptions, or {@link #toString()}.
 */
public final class BetaServiceCredentialVerifier {

    public static final String SERVICE_ID = "platform-beta";
    public static final String AUTHORITY = "SHARED_SIGNUP_INTERNAL";
    static final int MIN_SECRET_LENGTH = 32;

    private final byte[] secretDigest;

    /**
     * @param otherSecrets secrets of other credentials (product claims, gateway). The Beta secret must differ
     *                     from every one of them so that one leaked value cannot open another door.
     */
    public BetaServiceCredentialVerifier(String betaSecret, List<String> otherSecrets) {
        if (betaSecret == null || betaSecret.isBlank() || betaSecret.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException(
                    "platform.identity.shared-signup.beta-service-secret must be at least 32 characters");
        }
        for (String other : otherSecrets) {
            if (other != null && !other.isBlank() && MessageDigest.isEqual(digest(betaSecret), digest(other))) {
                throw new IllegalStateException(
                        "platform.identity.shared-signup.beta-service-secret must differ from other service secrets");
            }
        }
        this.secretDigest = digest(betaSecret);
    }

    public boolean matches(String serviceId, String serviceSecret) {
        // Both comparisons always run so that a wrong id does not return faster than a wrong secret.
        boolean idMatches = serviceId != null && MessageDigest.isEqual(digest(SERVICE_ID), digest(serviceId));
        boolean secretMatches = serviceSecret != null && MessageDigest.isEqual(secretDigest, digest(serviceSecret));
        return idMatches & secretMatches;
    }

    public Authentication authenticatedPrincipal() {
        return new UsernamePasswordAuthenticationToken(SERVICE_ID, null, AuthorityUtils.createAuthorityList(AUTHORITY));
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    @Override
    public String toString() {
        return "BetaServiceCredentialVerifier[redacted]";
    }
}
