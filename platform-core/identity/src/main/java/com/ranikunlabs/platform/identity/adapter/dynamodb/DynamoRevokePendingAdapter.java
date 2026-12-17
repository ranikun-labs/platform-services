package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** {@link RevokePendingPort}의 DynamoDB 구현. 표식 모양은 {@code REVOKE_PENDING#<accountId>} / {@code REVOKE}(ConsistentRead). */
public class DynamoRevokePendingAdapter implements RevokePendingPort {

    private final DynamoDbClient dynamo;
    private final String identityTable;

    public DynamoRevokePendingAdapter(DynamoDbClient dynamo, String identityTable) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public boolean isOpen(UUID accountId) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", AttributeValue.builder().s(DynamoAccountStatusStoreAdapter.PENDING_PREFIX + accountId).build(),
                            "sk", AttributeValue.builder().s(DynamoAccountStatusStoreAdapter.PENDING_SK).build()))
                    .consistentRead(true).build()).item();
            return item != null && !item.isEmpty() && !item.containsKey(DynamoAccountStatusStoreAdapter.RESOLVED_AT);
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("revoke pending read failed", failure);
        }
    }
}
