package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

import java.util.Map;
import java.util.Objects;

/**
 * PutItem-only adapter for the identity-handoff table (contract §17.2.b, §17.3). It has no read or consume
 * method, so Core cannot reach nonces it did not write.
 */
public class DynamoIdentityHandoffAdapter implements IdentityHandoffStorePort {

    private final DynamoDbClient dynamo;
    private final String tableName;

    public DynamoIdentityHandoffAdapter(DynamoDbClient dynamo, String tableName) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.tableName = Objects.requireNonNull(tableName);
    }

    @Override
    public boolean putIfAbsent(HandoffRecord record) {
        Map<String, AttributeValue> item = Map.of(
                "nonceHash", s(record.nonceHash()),
                "accountId", s(record.accountId().toString()),
                "bindingHash", s(record.bindingHash()),
                "createdAt", n(record.createdAt()),
                "expiresAt", n(record.expiresAt()),
                "ttl", n(record.ttl()),
                // #98 미발효 계약 의존: §17.2.b attribute names and formats.
                "consentedAt", n(record.consentedAt()),
                "clientId", s(record.clientId()),
                "purpose", s(record.purpose()));
        try {
            dynamo.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(#h)")
                    .expressionAttributeNames(Map.of("#h", "nonceHash"))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException collision) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("identity-handoff write failed", failure);
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
