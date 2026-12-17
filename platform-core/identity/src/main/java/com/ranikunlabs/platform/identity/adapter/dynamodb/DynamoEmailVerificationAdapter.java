package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link EmailVerificationStore}의 DynamoDB 구현. 코드 행: pk {@code ACCT#<id>}, sk {@code EMAILCODE}
 * (codeHash·issuedAt·expiresAt·attempts·consumedAt). 원문 코드는 저장하지 않는다.
 *
 * <p>확인 Transact 항목 순서(고정): [0] 코드 소비 [1] account-status INACTIVE→ACTIVE(version+1, devAiAccess 미기록)
 * [2] EMAIL# 잠금 verifiedAt [3] GRANT_PENDING# 표식 [4] 감사. 하나라도 조건이 어긋나면 전부 쓰지 않는다.
 */
public class DynamoEmailVerificationAdapter implements EmailVerificationStore {

    static final String CODE_SK = "EMAILCODE";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final EmailIndexKeyer emailKeyer;
    private final DynamoTransactions transactions;

    public DynamoEmailVerificationAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, Clock clock, EmailIndexKeyer emailKeyer) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.transactions = new DynamoTransactions(dynamo, 0);
    }

    @Override
    public Optional<PendingCode> read(UUID accountId) {
        Map<String, AttributeValue> item = get(identityTable, Map.of("pk", s("ACCT#" + accountId), "sk", s(CODE_SK)));
        if (item.isEmpty() || item.containsKey("consumedAt")) {
            return Optional.empty();
        }
        try {
            return Optional.of(new PendingCode(item.get("codeHash").s(), Long.parseLong(item.get("expiresAt").n()),
                    Integer.parseInt(item.get("attempts").n()), Long.parseLong(item.get("issuedAt").n()),
                    item.get("lastAttemptAt") == null ? 0L : Long.parseLong(item.get("lastAttemptAt").n())));
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("email code row is malformed", malformed);
        }
    }

    @Override
    public boolean issue(UUID accountId, String codeHash, long issuedAt, long expiresAt, int expectedAttempts, int writtenAttempts,
                         long lastAttemptAt, Long previousIssuedAt) {
        Map<String, String> names;
        Map<String, AttributeValue> values;
        String condition;
        if (previousIssuedAt == null) {
            names = Map.of("#pk", "pk");
            values = Map.of();
            condition = "attribute_not_exists(#pk)";
        } else {
            names = Map.of("#pk", "pk", "#a", "attempts", "#ia", "issuedAt");
            values = Map.of(":carried", n(expectedAttempts), ":prev", n(previousIssuedAt));
            condition = "attribute_exists(#pk) AND #a = :carried AND #ia = :prev";
        }
        DynamoTransactions.requireMatchingPlaceholders(names, values, condition, condition);
        try {
            Map<String, AttributeValue> row = new java.util.HashMap<>(Map.of(
                    "pk", s("ACCT#" + accountId), "sk", s(CODE_SK),
                    "codeHash", s(codeHash), "issuedAt", n(issuedAt), "expiresAt", n(expiresAt),
                    "attempts", n(writtenAttempts), "ttl", n(expiresAt + 86_400)));
            if (lastAttemptAt > 0) {
                row.put("lastAttemptAt", n(lastAttemptAt));
            }
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(row)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values)).build());
            return true;
        } catch (ConditionalCheckFailedException raced) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email code write failed", failure);
        }
    }

    @Override
    public boolean reserveAttempt(UUID accountId, int maxAttempts, long now) {
        Map<String, String> names = Map.of("#a", "attempts", "#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt", "#la", "lastAttemptAt");
        Map<String, AttributeValue> values = Map.of(":one", n(1), ":max", n(maxAttempts), ":now", n(now));
        // lastAttemptAt은 임시 제한(상한 도달 뒤 일정 시간)의 시작점이다. 상한에 닿은 뒤에는 더 쓰이지 않아 제한 시간이 늘어나지 않는다.
        String update = "SET #a = #a + :one, #la = :now";
        String condition = "attribute_exists(#pk) AND attribute_not_exists(#c) AND #a < :max AND #exp > :now";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s("ACCT#" + accountId), "sk", s(CODE_SK)))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values)).build());
            return true;
        } catch (ConditionalCheckFailedException refused) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email code attempt write failed", failure);
        }
    }

    @Override
    public ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts) {
        Map<String, AttributeValue> profile = get(identityTable, Map.of("pk", s("ACCT#" + accountId), "sk", s("PROFILE")));
        Map<String, AttributeValue> status = get(accountStatusTable, Map.of("accountId", s(accountId.toString())));
        if (profile.isEmpty() || status.isEmpty() || profile.get("primaryEmail") == null
                || status.get("version") == null || status.get("version").n() == null) {
            return ConfirmResult.REJECTED;
        }
        long readVersion;
        try {
            readVersion = Long.parseLong(status.get("version").n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException("account-status version is malformed", malformed);
        }
        String emailPk = "EMAIL#" + emailKeyer.indexKey(profile.get("primaryEmail").s());
        long now = clock.instant().getEpochSecond();
        String acct = accountId.toString();

        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(identityTable, Map.of("pk", s("ACCT#" + acct), "sk", s(CODE_SK)),
                        "SET #c = :now",
                        "attribute_exists(#pk) AND attribute_not_exists(#c) AND #h = :hash AND #exp > :now AND #att <= :max",
                        Map.of("#pk", "pk", "#c", "consumedAt", "#h", "codeHash", "#exp", "expiresAt", "#att", "attempts"),
                        Map.of(":now", n(now), ":hash", s(codeHash), ":max", n(maxAttempts))),
                // devAiAccess는 쓰지 않는다(조건 f). 자격 부여는 별도 쓰기다.
                DynamoTransactions.update(accountStatusTable, Map.of("accountId", s(acct)),
                        "SET #s = :active, #v = :newV, #u = :now",
                        "#v = :readV AND #s = :inactive",
                        Map.of("#s", "accountStatus", "#v", "version", "#u", "updatedAt"),
                        Map.of(":active", s("ACTIVE"), ":inactive", s("INACTIVE"), ":newV", n(readVersion + 1),
                                ":readV", n(readVersion), ":now", n(now))),
                DynamoTransactions.update(identityTable, Map.of("pk", s(emailPk), "sk", s("OWNER")),
                        "SET #va = :now",
                        "#a = :acct AND attribute_not_exists(#va)",
                        Map.of("#a", "accountId", "#va", "verifiedAt"),
                        Map.of(":now", n(now), ":acct", s(acct))),
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(DynamoGrantPendingAdapter.PREFIX + acct), "sk", s(DynamoGrantPendingAdapter.SORT),
                                "createdAt", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s("AUDIT#" + now + "#" + SecureTokenGenerator.uuidV4()),
                                "action", s("EMAIL_VERIFIED"), "at", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        return switch (transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> ConfirmResult.CONFIRMED;
            case DynamoTransactions.ConditionFailed ignored -> ConfirmResult.REJECTED;
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException("email verification kept conflicting", new IllegalStateException("conflict"));
        };
    }

    private Map<String, AttributeValue> get(String table, Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email verification read failed", failure);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
