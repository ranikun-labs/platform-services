package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

import java.util.HashMap;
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
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("nonceHash", s(record.nonceHash()));
        item.put("accountId", s(record.accountId().toString()));
        item.put("bindingHash", s(record.bindingHash()));
        item.put("createdAt", n(record.createdAt()));
        item.put("expiresAt", n(record.expiresAt()));
        item.put("ttl", n(record.ttl()));
        // #98 미발효 계약 의존: §17.2.b attribute names and formats.
        item.put("clientId", s(record.clientId()));
        item.put("purpose", s(record.purpose()));
        if (HandoffRecord.PURPOSE_LOGIN_BRIDGE.equals(record.purpose())) {
            item.put("consentedAt", n(record.consentedAt()));
            if (record.interactionUid() != null) {
                item.put("interactionUid", s(record.interactionUid()));
            }
            // §17.2.b scope: the canonical scope the user consented to (G5). Written here; equality is judged at consume time.
            item.put("scope", s(record.scope()));
        } else {
            // disconnect never carries consentedAt: a disconnect does not create consent (§10.2.b).
            item.put("disconnectKey", s(record.disconnectKey()));
            item.put("interactionUid", s(record.interactionUid()));
        }
        try {
            dynamo.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(#h)")
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(Map.of("#h", "nonceHash")))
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
