package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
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
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 연결 확인 기록의 DynamoDB 구현(부록 M.7.3). 행은 {@code ACCT#<accountId>} / {@code CONNECTCHECK#<sha256(interactionUid)>}이고
 * 이메일별 횟수는 {@code EMAIL#<색인>} / {@code CONNECTSENDS}·{@code CONNECTATTEMPTS}다. 가입 메일의 횟수와 섞이지 않는다.
 * 연결 요청, 코드, 이메일의 원문은 저장하지 않는다. 만료는 저장된 시각으로만 판정하고 ttl은 정리에만 쓴다.
 */
public final class DynamoConnectCodeStore implements ConnectCodeStore {

    static final String CHECK_PREFIX = "CONNECTCHECK#";
    static final String SENDS_SK = "CONNECTSENDS";
    static final String ATTEMPTS_SK = "CONNECTATTEMPTS";
    static final String AUDIT_VERIFIED = "DEV_AI_CONNECT_CODE_VERIFIED";
    private static final long DAY_SECONDS = 86_400;
    private static final int DAILY_SENDS = 10;
    private static final int DAILY_ATTEMPTS = 20;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final EmailIndexKeyer emailKeyer;
    private final DynamoTransactions transactions;
    private final DynamoEmailWindowCounter sends;
    private final DynamoEmailWindowCounter attempts;

    public DynamoConnectCodeStore(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, long conflictRetryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
        this.sends = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, SENDS_SK);
        this.attempts = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, ATTEMPTS_SK);
    }

    @Override
    public Optional<Check> find(Key key) {
        Map<String, AttributeValue> row = get(rowKey(key.accountId(), key.interactionUid()));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Check(row.get("clientId").s(), Objects.requireNonNull(row.get("loginRef").s()),
                    Objects.requireNonNull(row.get("codeHash").s()), Long.parseLong(row.get("codeExpiresAt").n()),
                    Integer.parseInt(row.get("attempts").n()), Integer.parseInt(row.get("sends").n()),
                    Long.parseLong(row.get("lastSentAt").n()),
                    row.containsKey("verifiedAt") ? Long.valueOf(row.get("verifiedAt").n()) : null));
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("connect check row is malformed", malformed);
        }
    }

    @Override
    public Optional<String> verifiedEmail(UUID accountId) {
        AttributeValue email = get(key("ACCT#" + accountId, "PROFILE")).get("primaryEmail");
        if (email == null || email.s() == null) {
            return Optional.empty();
        }
        Map<String, AttributeValue> lock = get(key("EMAIL#" + emailKeyer.indexKey(email.s()), "OWNER"));
        AttributeValue owner = lock.get("accountId");
        return owner != null && accountId.toString().equals(owner.s()) && lock.containsKey("verifiedAt")
                ? Optional.of(email.s()) : Optional.empty();
    }

    @Override
    public boolean reserveSend(String email, long now) {
        return sends.reserve(email, now, DAILY_SENDS, DAY_SECONDS);
    }

    @Override
    public boolean reserveAttempt(String email, long now) {
        return attempts.reserve(email, now, DAILY_ATTEMPTS, DAY_SECONDS);
    }

    @Override
    public boolean attemptsExhausted(String email, long now) {
        return attempts.exhausted(email, now, DAILY_ATTEMPTS, DAY_SECONDS);
    }

    @Override
    public boolean saveCode(Key key, Check read, Check next) {
        AttributeValue ttl = n(next.codeExpiresAt() + DevAiConnectCodeService.VERIFIED_SECONDS + DAY_SECONDS);
        if (read != null) {
            return update(key, "SET #hash = :next, #exp = :exp, #sends = :sends, #sent = :sent, #ttl = :ttl",
                    "#hash = :hash AND #client = :client AND #ref = :ref AND attribute_not_exists(#verified)",
                    Map.of("#hash", "codeHash", "#exp", "codeExpiresAt", "#sends", "sends", "#sent", "lastSentAt", "#ttl", "ttl",
                            "#client", "clientId", "#ref", "loginRef", "#verified", "verifiedAt"),
                    Map.of(":next", s(next.codeHash()), ":exp", n(next.codeExpiresAt()), ":sends", n(next.sends()),
                            ":sent", n(next.lastSentAt()), ":ttl", ttl, ":hash", s(read.codeHash()),
                            ":client", s(read.clientId()), ":ref", s(read.loginRef())));
        }
        Map<String, AttributeValue> item = new HashMap<>(rowKey(key.accountId(), key.interactionUid()));
        item.put("clientId", s(next.clientId()));
        item.put("loginRef", s(next.loginRef()));
        item.put("codeHash", s(next.codeHash()));
        item.put("codeExpiresAt", n(next.codeExpiresAt()));
        item.put("attempts", n(next.attempts()));
        item.put("sends", n(next.sends()));
        item.put("lastSentAt", n(next.lastSentAt()));
        item.put("ttl", ttl);
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(item)
                    .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", "pk")).build());
            return true;
        } catch (ConditionalCheckFailedException already) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("connect code write failed", failure);
        }
    }

    @Override
    public boolean raiseAttempts(Key key, Check read) {
        return update(key, "SET #attempts = :next", "#attempts = :read AND #hash = :hash AND attribute_not_exists(#verified)",
                Map.of("#attempts", "attempts", "#hash", "codeHash", "#verified", "verifiedAt"),
                Map.of(":next", n(read.attempts() + 1L), ":read", n(read.attempts()), ":hash", s(read.codeHash())));
    }

    @Override
    public boolean markVerified(Key key, Check read, long now) {
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(identityTable, rowKey(key.accountId(), key.interactionUid()), "SET #verified = :now",
                        "#hash = :hash AND #client = :client AND #ref = :ref AND #exp > :now AND attribute_not_exists(#verified)",
                        Map.of("#verified", "verifiedAt", "#hash", "codeHash", "#client", "clientId", "#ref", "loginRef", "#exp", "codeExpiresAt"),
                        Map.of(":now", n(now), ":hash", s(read.codeHash()), ":client", s(read.clientId()), ":ref", s(read.loginRef()))),
                DynamoTransactions.put(identityTable, auditItem(key.accountId(), AUDIT_VERIFIED, read.clientId(), true, now),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        return switch (transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> true;
            case DynamoTransactions.ConditionFailed ignored -> false;
            case DynamoTransactions.Conflict ignored -> throw new AccountStatusStoreException("connect code confirm kept conflicting", null);
        };
    }

    @Override
    public void audit(UUID accountId, String action, String clientId, boolean success, long now) {
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(auditItem(accountId, action, clientId, success, now))
                    .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", "pk")).build());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("connect code audit write failed", failure);
        }
    }

    private static Map<String, AttributeValue> auditItem(UUID accountId, String action, String clientId, boolean success, long now) {
        Map<String, AttributeValue> item = new HashMap<>(DynamoGoogleAccountAdapter.auditItem(
                accountId, action, "connect", success ? "SUCCESS" : "REFUSED", null, now));
        item.put("clientId", s(clientId));
        return item;
    }

    // ---- 동의 경로가 같은 조건을 쓴다 ---------------------------------------------------

    static Map<String, AttributeValue> rowKey(UUID accountId, String interactionUid) {
        return key("ACCT#" + accountId, CHECK_PREFIX + sha256Hex(interactionUid));
    }

    /** 이 로그인, 이 앱의 확인이 있고 효력이 남아 있어야 한다. 동의 확정 트랜잭션의 한 항목이다. */
    static TransactWriteItem requireConfirmed(String identityTable, UUID accountId, String clientId, String interactionUid,
                                              String loginRef, long now) {
        return DynamoTransactions.check(identityTable, rowKey(accountId, interactionUid),
                "#client = :client AND #ref = :ref AND #verified >= :floor",
                Map.of("#client", "clientId", "#ref", "loginRef", "#verified", "verifiedAt"),
                Map.of(":client", s(clientId), ":ref", s(loginRef), ":floor", n(now - DevAiConnectCodeService.VERIFIED_SECONDS)));
    }

    private boolean update(Key key, String update, String condition, Map<String, String> names, Map<String, AttributeValue> values) {
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable).key(rowKey(key.accountId(), key.interactionUid()))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values).build());
            return true;
        } catch (ConditionalCheckFailedException changed) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("connect check write failed", failure);
        }
    }

    private Map<String, AttributeValue> get(Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("connect check read failed", failure);
        }
    }

    private static Map<String, AttributeValue> key(String pk, String sk) {
        return Map.of("pk", s(pk), "sk", s(sk));
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
