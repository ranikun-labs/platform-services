package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Consent confirmation token store on the identity table (contract §10.2 G4), for store=dynamodb. It replaces the
 * Redis adapter on this path: Redis connectivity from a non-VPC Lambda is UNKNOWN, and Redis cannot be the source of
 * truth for authentication.
 *
 * <p>Item: pk {@code CONSENT#<sha256(token)>}, sk {@code TOKEN}. Only the hash of the token is stored. Attributes:
 * {@code fingerprint} (account, Bearer hash, interaction, client, scope), {@code expiresAt} (epoch seconds, 300 s),
 * {@code ttl} (cleanup only), and {@code consumedAt} once used.
 *
 * <p>Consume is one conditional {@code UpdateItem} (no {@code DeleteItem}, which IAM does not grant): the condition
 * is {@code attribute_exists AND attribute_not_exists(consumedAt) AND expiresAt > :now AND fingerprint = :fp}. The
 * expiry is judged by comparing {@code expiresAt} with the clock, never by the TTL deletion (which can lag by days).
 * Absent, used, expired, and mismatched tokens are all {@link Outcome#INVALID}; expiry is deliberately not reported
 * as {@code EXPIRED} so the confirm route answers all of them with the same 403. A store failure is thrown and is
 * never treated as a success.
 */
public class DynamoConsentConfirmTokenAdapter implements ConsentConfirmTokenPort, ConsentConfirmTokenIssuePort {

    static final String PREFIX = "CONSENT#";
    static final String SORT = "TOKEN";
    static final long LIFETIME_SECONDS = 300;
    private static final long CLEANUP_GRACE_SECONDS = 86_400;
    private static final int TOKEN_BYTES = 32;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public DynamoConsentConfirmTokenAdapter(DynamoDbClient dynamo, String identityTable, Clock clock) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public String issue(UUID accountId, String clientId, String interactionUid, String bearerSha256, String scope) {
        byte[] raw = new byte[TOKEN_BYTES];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        long now = clock.instant().getEpochSecond();
        Map<String, String> names = Map.of("#pk", "pk");
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable)
                    .item(Map.of(
                            "pk", s(PREFIX + sha256Hex(token)), "sk", s(SORT),
                            "fingerprint", s(fingerprint(accountId, bearerSha256, interactionUid, clientId, scope)),
                            "expiresAt", n(now + LIFETIME_SECONDS),
                            "ttl", n(now + LIFETIME_SECONDS + CLEANUP_GRACE_SECONDS)))
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(names).build());
        } catch (ConditionalCheckFailedException collision) {
            throw unavailable(collision);
        } catch (SdkException failure) {
            throw unavailable(failure);
        }
        return token;
    }

    @Override
    public Outcome consume(Claim claim) {
        long now = clock.instant().getEpochSecond();
        Map<String, AttributeValue> key = Map.of("pk", s(PREFIX + sha256Hex(claim.rawToken())), "sk", s(SORT));
        String expected = fingerprint(claim.accountId(), claim.bearerSha256(), claim.interactionUid(), claim.clientId(), claim.scope());

        Map<String, AttributeValue> stored;
        try {
            stored = dynamo.getItem(GetItemRequest.builder().tableName(identityTable).key(key).consistentRead(true).build()).item();
        } catch (SdkException failure) {
            throw unavailable(failure);
        }
        if (stored == null || stored.isEmpty() || stored.containsKey("consumedAt")) {
            return Outcome.INVALID;
        }
        AttributeValue storedFingerprint = stored.get("fingerprint");
        boolean bound = storedFingerprint != null && storedFingerprint.s() != null && MessageDigest.isEqual(
                storedFingerprint.s().getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
        if (!bound) {
            // A mismatched presentation burns the token (same as the Redis GETDEL behaviour), best effort.
            conditionalConsume(key, now, null);
            return Outcome.INVALID;
        }
        return conditionalConsume(key, now, expected) ? Outcome.CONSUMED : Outcome.INVALID;
    }

    /** @return true when this call is the one that consumed the token */
    private boolean conditionalConsume(Map<String, AttributeValue> key, long now, String fingerprintOrNull) {
        Map<String, String> names = fingerprintOrNull == null
                ? Map.of("#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt")
                : Map.of("#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt", "#fp", "fingerprint");
        Map<String, AttributeValue> values = fingerprintOrNull == null
                ? Map.of(":now", n(now))
                : Map.of(":now", n(now), ":fp", s(fingerprintOrNull));
        String condition = "attribute_exists(#pk) AND attribute_not_exists(#c) AND #exp > :now"
                + (fingerprintOrNull == null ? "" : " AND #fp = :fp");
        String update = "SET #c = :now";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable).key(key)
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values).build());
            return true;
        } catch (ConditionalCheckFailedException lost) {
            return false;
        } catch (SdkException failure) {
            if (fingerprintOrNull == null) {
                return false;
            }
            throw unavailable(failure);
        }
    }

    private static String fingerprint(UUID accountId, String bearerSha256, String interactionUid, String clientId, String scope) {
        return sha256Hex(accountId + "\n" + bearerSha256 + "\n" + interactionUid + "\n" + clientId + "\n" + scope);
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ConsentConfirmTokenStoreUnavailableException unavailable(Throwable cause) {
        return new ConsentConfirmTokenStoreUnavailableException("consent confirmation token store is unavailable", cause);
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
