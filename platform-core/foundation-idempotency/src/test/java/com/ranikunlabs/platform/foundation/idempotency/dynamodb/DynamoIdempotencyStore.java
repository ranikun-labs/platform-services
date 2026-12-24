package com.ranikunlabs.platform.foundation.idempotency.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyGuard;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyRecord;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyScope;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyStore;
import com.ranikunlabs.platform.foundation.idempotency.IdempotentWriteRejectedException;
import com.ranikunlabs.platform.foundation.idempotency.RequestFingerprint;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB 참조 구현(시험 전용). 리소스 항목과 guard 항목을 한 TransactWriteItems로 쓴다.
 *
 * <ul>
 *   <li>[0] 리소스 항목: {@code attribute_not_exists}. 거절되면 업무 쓰기 실패다(같은 리소스 ID).</li>
 *   <li>[1] guard 항목: {@code attribute_not_exists}. 거절되면 승자가 이미 기록했다. 강한 일관성 읽기로 지문을 비교한다.</li>
 * </ul>
 *
 * <p>TransactWriteItems의 ClientRequestToken은 이 구현에서 멱등 키가 아니다. 호출마다 새 값을 넣고, 재시도 때만 같은 값을 쓴다.
 * 업무 멱등성은 guard 항목이 지킨다.
 */
final class DynamoIdempotencyStore implements IdempotencyStore {

    private static final String RESOURCE_SORT_KEY = "RESOURCE";
    private static final String NOT_EXISTS = "attribute_not_exists(#pk)";

    private final DynamoDbClient dynamo;
    private final String table;
    private final DynamoTransactions transactions;

    DynamoIdempotencyStore(DynamoDbClient dynamo, String table) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.table = Objects.requireNonNull(table);
        this.transactions = new DynamoTransactions(dynamo, 0);
    }

    @Override
    public IdempotencyOutcome createOnce(IdempotencyScope scope, String requestFingerprint, String resourceId) {
        RequestFingerprint.requireWellFormed(requestFingerprint);
        String guardKey = IdempotencyGuard.keyOf(scope);
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.put(table,
                        Map.of("pk", s(resourcePk(resourceId)), "sk", s(RESOURCE_SORT_KEY), "resourceId", s(resourceId)),
                        NOT_EXISTS, Map.of("#pk", "pk"), Map.of()),
                DynamoTransactions.put(table,
                        Map.of("pk", s(guardKey), "sk", s(IdempotencyGuard.DYNAMO_SORT_KEY),
                                "fingerprint", s(requestFingerprint), "resourceId", s(resourceId)),
                        NOT_EXISTS, Map.of("#pk", "pk"), Map.of()));

        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(items, UUID.randomUUID().toString());
        if (outcome instanceof DynamoTransactions.Committed) {
            return new IdempotencyOutcome.Created(resourceId);
        }
        if (outcome instanceof DynamoTransactions.ConditionFailed failed) {
            if (failed.index() == 0) {
                throw new IdempotentWriteRejectedException("business write rejected; nothing committed", null);
            }
            return replayOrReject(guardKey, requestFingerprint);
        }
        throw new IdempotentWriteRejectedException("transaction kept conflicting; nothing committed", null);
    }

    @Override
    public Optional<IdempotencyRecord> find(IdempotencyScope scope) {
        return readGuard(IdempotencyGuard.keyOf(scope))
                .map(item -> new IdempotencyRecord(scope, item.get("fingerprint").s(), item.get("resourceId").s()));
    }

    private IdempotencyOutcome replayOrReject(String guardKey, String requestFingerprint) {
        Map<String, AttributeValue> winner = readGuard(guardKey).orElseThrow(() ->
                new IdempotentWriteRejectedException("guard conflict without a visible record", null));
        if (!winner.get("fingerprint").s().equals(requestFingerprint)) {
            return new IdempotencyOutcome.KeyReused();
        }
        return new IdempotencyOutcome.Replayed(winner.get("resourceId").s());
    }

    private Optional<Map<String, AttributeValue>> readGuard(String guardKey) {
        Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                .tableName(table)
                .key(Map.of("pk", s(guardKey), "sk", s(IdempotencyGuard.DYNAMO_SORT_KEY)))
                .consistentRead(true)
                .build()).item();
        return item == null || item.isEmpty() ? Optional.empty() : Optional.of(item);
    }

    /** 시험 시드용. 멱등 기록 없이 리소스 항목만 쓴다. */
    void seedResource(String resourceId) {
        dynamo.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder()
                .tableName(table)
                .item(Map.of("pk", s(resourcePk(resourceId)), "sk", s(RESOURCE_SORT_KEY), "resourceId", s(resourceId)))
                .build());
    }

    boolean resourceExists(String resourceId) {
        return dynamo.getItem(GetItemRequest.builder()
                .tableName(table)
                .key(Map.of("pk", s(resourcePk(resourceId)), "sk", s(RESOURCE_SORT_KEY)))
                .consistentRead(true)
                .build()).hasItem();
    }

    long resourceCount() {
        return dynamo.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(table)
                .filterExpression("#sk = :r")
                .expressionAttributeNames(Map.of("#sk", "sk"))
                .expressionAttributeValues(Map.of(":r", s(RESOURCE_SORT_KEY)))
                .consistentRead(true)
                .select(software.amazon.awssdk.services.dynamodb.model.Select.COUNT)
                .build()).count();
    }

    private static String resourcePk(String resourceId) {
        return "RES#" + resourceId;
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
