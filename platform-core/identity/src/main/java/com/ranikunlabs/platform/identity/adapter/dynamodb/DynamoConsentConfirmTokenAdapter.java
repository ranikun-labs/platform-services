package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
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
 * <p>Consume is one transaction of two items (no {@code DeleteItem}, which IAM does not grant). The first marks the token
 * used, the second records that this login served this interaction (appendix M.3): pk {@code ACCT#<accountId>}, sk
 * {@code LOGINUSE#<loginAt>}, written only when absent or already recorded for the same interaction hash. Either both are
 * written or neither. The token condition is judged first. Conflicts alone are retried a bounded number of times and then
 * reported as a store failure. The token condition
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
    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;
    static final String LOGIN_USE_PREFIX = "LOGINUSE#";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final Clock clock;
    private final DynamoTransactions transactions;
    private final SecureRandom random = new SecureRandom();

    public DynamoConsentConfirmTokenAdapter(DynamoDbClient dynamo, String identityTable, Clock clock) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.clock = Objects.requireNonNull(clock);
        this.transactions = new DynamoTransactions(dynamo, CONFLICT_RETRY_DELAY_MILLIS);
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
            // Google 로그인의 확정은 실패하면 아무것도 바꾸지 않는다(부록 M.7.3).
            if (!claim.login().isGoogle()) {
                burn(key, now);
            }
            return Outcome.INVALID;
        }
        return consumeWithLogin(key, now, expected, claim);
    }

    /** [0] 토큰 소비, [1] 비밀번호 로그인은 로그인 사용 기록, Google 로그인은 연결 확인 검사. 둘 다 어긋나면 앞선 항목(토큰)으로 답한다. */
    private Outcome consumeWithLogin(Map<String, AttributeValue> key, long now, String fingerprint, Claim claim) {
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(identityTable, key, "SET #c = :now",
                        "attribute_exists(#pk) AND attribute_not_exists(#c) AND #exp > :now AND #fp = :fp",
                        Map.of("#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt", "#fp", "fingerprint"),
                        Map.of(":now", n(now), ":fp", s(fingerprint))),
                claim.login().isGoogle()
                        ? DynamoConnectCodeStore.requireConfirmed(identityTable, claim.accountId(), claim.clientId(), claim.interactionUid(),
                                claim.login().ref(), now)
                        : loginUse(claim));
        DynamoTransactions.Outcome outcome;
        try {
            outcome = transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString());
        } catch (AccountStatusStoreException failure) {
            throw unavailable(failure);
        }
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> Outcome.CONSUMED;
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> Outcome.INVALID;
            case DynamoTransactions.ConditionFailed ignored ->
                    claim.login().isGoogle() ? Outcome.CONNECT_NOT_CONFIRMED : Outcome.LOGIN_ALREADY_USED;
            case DynamoTransactions.Conflict ignored -> throw unavailable(null);
        };
    }

    /** 인증 한 번은 연결 요청 하나에만 쓴다(부록 M.3). 같은 연결 요청은 다시 확정할 수 있다. */
    private TransactWriteItem loginUse(Claim claim) {
        String interactionHash = sha256Hex(claim.interactionUid());
        long authenticatedAt = claim.login().authenticatedAt();
        return DynamoTransactions.put(identityTable,
                Map.of("pk", s("ACCT#" + claim.accountId()), "sk", s(LOGIN_USE_PREFIX + authenticatedAt),
                        "interactionHash", s(interactionHash),
                        "ttl", n(authenticatedAt + LoginEvidence.WINDOW_SECONDS + CLEANUP_GRACE_SECONDS)),
                "attribute_not_exists(#pk) OR #ih = :ih",
                Map.of("#pk", "pk", "#ih", "interactionHash"), Map.of(":ih", s(interactionHash)));
    }

    @Override
    public boolean connectConfirmed(UUID accountId, String clientId, String interactionUid, String loginRef) {
        Map<String, AttributeValue> row;
        try {
            row = dynamo.getItem(GetItemRequest.builder().tableName(identityTable)
                    .key(DynamoConnectCodeStore.rowKey(accountId, interactionUid)).consistentRead(true).build()).item();
        } catch (SdkException failure) {
            throw unavailable(failure);
        }
        // 확정 트랜잭션의 조건(DynamoConnectCodeStore.requireConfirmed)과 같은 판정이다.
        return row != null && s(clientId).equals(row.get("clientId")) && s(loginRef).equals(row.get("loginRef"))
                && row.containsKey("verifiedAt") && Long.parseLong(row.get("verifiedAt").n())
                        >= clock.instant().getEpochSecond() - DevAiConnectCodeService.VERIFIED_SECONDS;
    }

    private void burn(Map<String, AttributeValue> key, long now) {
        Map<String, String> names = Map.of("#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt");
        Map<String, AttributeValue> values = Map.of(":now", n(now));
        String condition = "attribute_exists(#pk) AND attribute_not_exists(#c) AND #exp > :now";
        String update = "SET #c = :now";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable).key(key)
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values).build());
        } catch (SdkException ignored) {
            // 어느 쪽이든 이 제시는 INVALID다.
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
