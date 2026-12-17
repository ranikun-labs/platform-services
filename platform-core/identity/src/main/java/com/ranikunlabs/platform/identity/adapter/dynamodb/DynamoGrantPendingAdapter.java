package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GrantPendingPort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link GrantPendingPort}의 DynamoDB 구현. 표식 모양: pk {@code GRANT_PENDING#<accountId>}, sk {@code GRANT},
 * 속성 createdAt·resolvedAt(작성자 확정안, REVOKE_PENDING#과 대칭). 표식 생성은 이메일 인증 Transact가 한다.
 * 이 어댑터는 읽기와 종결만 한다. Delete는 없다.
 */
public class DynamoGrantPendingAdapter implements GrantPendingPort {

    static final String PREFIX = "GRANT_PENDING#";
    static final String SORT = "GRANT";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final Clock clock;

    public DynamoGrantPendingAdapter(DynamoDbClient dynamo, String identityTable, Clock clock) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public boolean isPending(UUID accountId) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable).key(key(accountId)).consistentRead(true).build()).item();
            return item != null && !item.isEmpty() && !item.containsKey("resolvedAt");
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("grant pending read failed", failure);
        }
    }

    @Override
    public void resolve(UUID accountId) {
        Map<String, String> names = Map.of("#pk", "pk", "#res", "resolvedAt");
        Map<String, AttributeValue> values = Map.of(":now",
                AttributeValue.builder().n(Long.toString(clock.instant().getEpochSecond())).build());
        String update = "SET #res = :now";
        String condition = "attribute_exists(#pk) AND attribute_not_exists(#res)";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable).key(key(accountId))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                    .build());
        } catch (ConditionalCheckFailedException alreadyResolvedOrAbsent) {
            // 닫을 것이 없다.
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("grant pending resolve failed", failure);
        }
    }

    private static Map<String, AttributeValue> key(UUID accountId) {
        return Map.of("pk", AttributeValue.builder().s(PREFIX + accountId).build(),
                "sk", AttributeValue.builder().s(SORT).build());
    }
}
