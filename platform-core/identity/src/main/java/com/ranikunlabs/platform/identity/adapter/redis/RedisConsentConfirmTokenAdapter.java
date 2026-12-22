package com.ranikunlabs.platform.identity.adapter.redis;

import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Stores the one-time G4 consent confirmation token in the existing Identity Redis (RPL-447).
 *
 * <p>Issue: a 32-byte {@link SecureRandom} token is returned once. Redis holds only
 * {@code devai:consent:<sha256(token)>} with a binding fingerprint as the value, and that key expires after the
 * configured TTL (300 seconds in production). The raw token is never written to Redis, logged, or kept in a field.
 *
 * <p>Consume: a single {@code GETDEL} takes the entry out atomically, so when two requests race for the same token
 * only one can get the value. The fingerprint is then compared with the request's binding. A mismatch is refused,
 * and the entry is already gone, so the token cannot be retried with the right binding.
 *
 * <p>Expiry is reported as {@link ConsentConfirmTokenPort.Outcome#INVALID}, not {@code EXPIRED}. {@code GETDEL}
 * returns nothing for both an expired key and a used key, so the two cannot be told apart without extra state.
 *
 * <p>This adapter does not record the use of a login ({@code loginAt}). It serves only product Bearers, which carry no login
 * evidence and are refused before consume; Dev AI tokens always use the DynamoDB adapter.
 *
 * <p>Every Redis failure is a {@link ConsentConfirmTokenStoreUnavailableException} (fail-closed).
 */
public class RedisConsentConfirmTokenAdapter implements ConsentConfirmTokenIssuePort, ConsentConfirmTokenPort {

    static final String KEY_PREFIX = "devai:consent:";

    /** 256 bits of CSPRNG output. The contract requires at least 128 bits. */
    private static final int TOKEN_BYTES = 32;

    private final StringRedisTemplate redisTemplate;
    private final SecureRandom random;
    private final Duration ttl;

    public RedisConsentConfirmTokenAdapter(StringRedisTemplate redisTemplate, SecureRandom random, Duration ttl) {
        this.redisTemplate = Objects.requireNonNull(redisTemplate);
        this.random = Objects.requireNonNull(random);
        this.ttl = Objects.requireNonNull(ttl);
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("consent token TTL must be positive");
        }
    }

    @Override
    public String issue(UUID accountId, String clientId, String interactionUid, String bearerSha256,
                        String scope) {
        byte[] raw = new byte[TOKEN_BYTES];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Boolean stored;
        try {
            stored = redisTemplate.opsForValue().setIfAbsent(
                    key(token), fingerprint(accountId, bearerSha256, interactionUid, clientId, scope), ttl);
        } catch (DataAccessException storeFailure) {
            throw unavailable(storeFailure);
        }
        // A null or false result (collision or unknown outcome) is refused, so no token is handed out unless it is stored.
        if (!Boolean.TRUE.equals(stored)) {
            throw unavailable(null);
        }
        return token;
    }

    @Override
    public Outcome consume(Claim claim) {
        String stored;
        try {
            stored = redisTemplate.opsForValue().getAndDelete(key(claim.rawToken()));
        } catch (DataAccessException storeFailure) {
            throw unavailable(storeFailure);
        }
        if (stored == null) {
            return Outcome.INVALID;
        }
        String expected = fingerprint(claim.accountId(), claim.bearerSha256(), claim.interactionUid(), claim.clientId(),
                claim.scope());
        boolean bound = MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
        return bound ? Outcome.CONSUMED : Outcome.INVALID;
    }

    private static String key(String rawToken) {
        return KEY_PREFIX + sha256Hex(rawToken);
    }

    /**
     * Binds the token to the account, the Bearer access token (only its SHA-256 hex, RPL-447), the interaction, and the
     * client. Newline separators are safe: the hex hash has no whitespace, and clientId and interactionUid are validated
     * to exclude whitespace before this point.
     *
     * <p>Consequence: a Bearer refresh changes the hash, so a token issued under the old Bearer is refused (fail-closed).
     * The user must reopen the consent screen to get a new token.
     */
    private static String fingerprint(UUID accountId, String bearerSha256, String interactionUid, String clientId,
                                      String scope) {
        return sha256Hex(accountId + "\n" + bearerSha256 + "\n" + interactionUid + "\n" + clientId + "\n" + scope);
    }

    private static ConsentConfirmTokenStoreUnavailableException unavailable(Throwable cause) {
        return new ConsentConfirmTokenStoreUnavailableException("consent confirmation token store is unavailable", cause);
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
