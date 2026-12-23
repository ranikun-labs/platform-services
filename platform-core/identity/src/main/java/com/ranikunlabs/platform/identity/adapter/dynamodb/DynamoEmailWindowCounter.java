package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.Map;
import java.util.Objects;

/**
 * 이메일 하나에 대한 기간별 횟수. 행: pk {@code EMAIL#<HMAC 색인>}, sk는 용도별 이름(windowStart·attemptCount·ttl).
 * 이메일 평문은 저장하지 않는다. 기간은 첫 기록 시각에서 시작해 고정이고(슬라이딩이 아니다) TTL은 기간 끝 시각이다.
 */
final class DynamoEmailWindowCounter {

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final EmailIndexKeyer emailKeyer;
    private final String sortKey;

    DynamoEmailWindowCounter(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, String sortKey) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.sortKey = Objects.requireNonNull(sortKey);
    }

    /** 기간 안 횟수가 상한에 닿았는지 본다(읽기 전용). */
    boolean exhausted(String email, long now, int limit, long windowSeconds) {
        Map<String, AttributeValue> row = get(Map.of("pk", s(partitionKey(email)), "sk", s(sortKey)));
        if (row.isEmpty()) {
            return false;
        }
        try {
            long windowStart = Long.parseLong(row.get("windowStart").n());
            long count = Long.parseLong(row.get("attemptCount").n());
            return windowStart > now - windowSeconds && count >= limit;
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("email window row is malformed", malformed);
        }
    }

    /** 기간 안 횟수가 상한 미만일 때만 1 올린다. 동시 요청이 몇 건이든 상한을 넘지 않는다. 상한에 닿았으면 false다. */
    boolean reserve(String email, long now, int limit, long windowSeconds) {
        long floor = now - windowSeconds;
        // 진행 중 기간에서 올리기 → 기간 열기 → 다시 올리기. 두 번째 시도 사이에 다른 요청이 기간을 열었을 때도 상한은 넘지 않는다.
        return incrementInWindow(email, limit, floor)
                || openWindow(email, now, windowSeconds, floor)
                || incrementInWindow(email, limit, floor);
    }

    private boolean incrementInWindow(String email, int limit, long floor) {
        Map<String, String> names = Map.of("#pk", "pk", "#c", "attemptCount", "#ws", "windowStart");
        Map<String, AttributeValue> values = Map.of(":one", n(1), ":max", n(limit), ":floor", n(floor));
        String update = "SET #c = #c + :one";
        String condition = "attribute_exists(#pk) AND #ws > :floor AND #c < :max";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s(partitionKey(email)), "sk", s(sortKey)))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values).build());
            return true;
        } catch (ConditionalCheckFailedException refused) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email window write failed", failure);
        }
    }

    private boolean openWindow(String email, long now, long windowSeconds, long floor) {
        Map<String, String> names = Map.of("#pk", "pk", "#c", "attemptCount", "#ws", "windowStart", "#ttl", "ttl");
        Map<String, AttributeValue> values = Map.of(":one", n(1), ":now", n(now), ":floor", n(floor),
                ":ttl", n(now + windowSeconds));
        String update = "SET #ws = :now, #c = :one, #ttl = :ttl";
        String condition = "attribute_not_exists(#pk) OR #ws <= :floor";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s(partitionKey(email)), "sk", s(sortKey)))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values).build());
            return true;
        } catch (ConditionalCheckFailedException refused) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email window open failed", failure);
        }
    }

    private String partitionKey(String email) {
        return "EMAIL#" + emailKeyer.indexKey(email);
    }

    private Map<String, AttributeValue> get(Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email window read failed", failure);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
