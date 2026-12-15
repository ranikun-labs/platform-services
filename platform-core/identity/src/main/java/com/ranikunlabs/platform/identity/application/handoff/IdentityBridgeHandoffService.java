package com.ranikunlabs.platform.identity.application.handoff;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Creates the one-time Identity Bridge handoff record (contract §10.2 step 2, §10.3, RPL-449).
 *
 * <p>Order: consent check, then strongly consistent ACTIVE check on the mirror, then nonce generation,
 * then a conditional PutItem. The raw nonce is returned to the caller and is never stored or logged.
 *
 * <p>Out of scope here: the consent screen, the HTTP endpoint, and the Dev AI entitlement check (O-18).
 */
public class IdentityBridgeHandoffService {

    /** Maximum handoff lifetime (contract §10.3). */
    static final long HANDOFF_LIFETIME_SECONDS = 60L;

    /** Server-side constant stored as the record purpose (contract §17.2.b). Never taken from the request. */
    static final String PURPOSE_LOGIN_BRIDGE = "login_bridge";

    /** 32 random bytes (256 bits). The contract requires at least 128 bits. */
    private static final int NONCE_BYTES = 32;
    private static final Pattern BINDING_HASH = Pattern.compile("^[0-9a-f]{64}$");

    private final AccountStatusMirrorPort accountStatus;
    private final IdentityHandoffStorePort handoffStore;
    private final Clock clock;
    private final long clockSkewSeconds;
    private final SecureRandom random;

    public IdentityBridgeHandoffService(
            AccountStatusMirrorPort accountStatus,
            IdentityHandoffStorePort handoffStore,
            Clock clock,
            long clockSkewSeconds,
            SecureRandom random
    ) {
        if (clockSkewSeconds < 0) {
            throw new IllegalArgumentException("clockSkewSeconds must not be negative");
        }
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.handoffStore = Objects.requireNonNull(handoffStore);
        this.clock = Objects.requireNonNull(clock);
        this.clockSkewSeconds = clockSkewSeconds;
        this.random = Objects.requireNonNull(random);
    }

    /**
     * @param clientId     the product client that starts the authorization (validated, not stored here)
     * @param bindingHash  lowercase hex SHA-256 computed by the OAuth Lambda. Core does not compute it (M-9).
     * @param consented    explicit consent from the Identity consent step
     * @param consentedAt  the instant consent was first confirmed. A retry for the same consent passes the same
     *                     value, and it is stored unchanged (§17.2.b, DEC-131)
     * @throws HandoffFailureException with a fixed reason for refusals
     * @throws com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException
     *         when the mirror cannot be read. This is fail-closed and is not a refusal reason.
     */
    public HandoffGrant createHandoff(
            UUID accountId,
            String clientId,
            String bindingHash,
            boolean consented,
            long consentedAt
    ) {
        Objects.requireNonNull(accountId);
        if (!consented) {
            throw new HandoffFailureException(Reason.CONSENT_MISSING);
        }
        if (clientId == null || clientId.isBlank()) {
            throw new HandoffFailureException(Reason.INVALID_CLIENT);
        }
        if (bindingHash == null || !BINDING_HASH.matcher(bindingHash).matches()) {
            throw new HandoffFailureException(Reason.INVALID_BINDING);
        }
        Optional<AccountStatusMirror> stored = accountStatus.read(accountId);
        if (stored.isEmpty() || stored.get().status() != AccountStatus.ACTIVE) {
            throw new HandoffFailureException(Reason.ACCOUNT_NOT_ACTIVE);
        }
        // Dev AI eligibility (contract §3.10, O-18). Fast refusal only. The OAuth Lambda decides at consume time.
        if (!stored.get().devAiGranted()) {
            throw new HandoffFailureException(Reason.DEV_AI_NOT_GRANTED);
        }

        String nonce = newNonce();
        long createdAt = clock.instant().getEpochSecond();
        long expiresAt = createdAt + HANDOFF_LIFETIME_SECONDS;
        HandoffRecord record = new HandoffRecord(
                sha256Hex(nonce),
                accountId,
                bindingHash,
                createdAt,
                expiresAt,
                createdAt + HANDOFF_LIFETIME_SECONDS + clockSkewSeconds,
                // consentedAt is the instant Core first confirmed consent (DEC-131). A retry passes the same value.
                consentedAt,
                clientId,
                PURPOSE_LOGIN_BRIDGE);
        if (!handoffStore.putIfAbsent(record)) {
            throw new HandoffFailureException(Reason.NONCE_COLLISION);
        }
        return new HandoffGrant(nonce, expiresAt);
    }

    private String newNonce() {
        byte[] raw = new byte[NONCE_BYTES];
        random.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
