package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoIdentityHandoffAdapter;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class DynamoIdentityHandoffAdapterTest {

    private final UUID account = UUID.randomUUID();
    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);

    @Test
    void handoffPutIsConditionalOnNonceHashAndHasNoReadOrConsume() {
        DynamoIdentityHandoffAdapter handoff = new DynamoIdentityHandoffAdapter(dynamo, "test-handoff");
        HandoffRecord record = HandoffRecord.loginBridge("a".repeat(64), account, "b".repeat(64), 1L, 61L, 91L, 1L, "client-42", "interaction-uid-0001", "read write");

        assertThat(handoff.putIfAbsent(record)).isTrue();

        var captor = forClass(PutItemRequest.class);
        verify(dynamo).putItem(captor.capture());
        assertThat(captor.getValue().conditionExpression()).isEqualTo("attribute_not_exists(#h)");
        assertThat(captor.getValue().item()).containsEntry("ttl", AttributeValue.builder().n("91").build());
        assertThat(captor.getValue().item()).containsEntry("consentedAt", AttributeValue.builder().n("1").build());
        assertThat(captor.getValue().item()).containsEntry("clientId", AttributeValue.builder().s("client-42").build());
        assertThat(captor.getValue().item()).containsEntry("purpose", AttributeValue.builder().s("login_bridge").build());
        // login_bridge stores the OAuth interaction for the OAuth-side check, and never a disconnectKey.
        assertThat(captor.getValue().item()).containsEntry("interactionUid", AttributeValue.builder().s("interaction-uid-0001").build());
        assertThat(captor.getValue().item()).containsEntry("scope", AttributeValue.builder().s("read write").build());
        assertThat(captor.getValue().item()).doesNotContainKey("disconnectKey");
        verify(dynamo, never()).getItem(any(GetItemRequest.class));
        verify(dynamo, never()).updateItem(any(UpdateItemRequest.class));
    }

    @Test
    void handoffCollisionIsAConditionFailureNotAnError() {
        DynamoIdentityHandoffAdapter handoff = new DynamoIdentityHandoffAdapter(dynamo, "test-handoff");
        doThrow(ConditionalCheckFailedException.builder().message("exists").build())
                .when(dynamo).putItem(any(PutItemRequest.class));

        assertThat(handoff.putIfAbsent(HandoffRecord.loginBridge("c".repeat(64), account, "b".repeat(64), 1L, 61L, 91L, 1L, "client-42", null, "read write"))).isFalse();
    }

    @Test
    void disconnectItemCarriesItsOwnFieldsAndNeverConsentedAt() {
        DynamoIdentityHandoffAdapter handoff = new DynamoIdentityHandoffAdapter(dynamo, "test-handoff");
        HandoffRecord record = HandoffRecord.disconnect("d".repeat(64), account, "b".repeat(64), 1L, 61L, 91L,
                "client-42", "disconnect-key-0001", "interaction-uid-0001");

        assertThat(handoff.putIfAbsent(record)).isTrue();

        var captor = forClass(PutItemRequest.class);
        verify(dynamo).putItem(captor.capture());
        var item = captor.getValue().item();
        assertThat(captor.getValue().conditionExpression()).isEqualTo("attribute_not_exists(#h)");
        assertThat(item).containsEntry("purpose", AttributeValue.builder().s("disconnect").build());
        assertThat(item).containsEntry("disconnectKey", AttributeValue.builder().s("disconnect-key-0001").build());
        assertThat(item).containsEntry("interactionUid", AttributeValue.builder().s("interaction-uid-0001").build());
        assertThat(item).containsEntry("bindingHash", AttributeValue.builder().s("b".repeat(64)).build());
        assertThat(item).containsEntry("clientId", AttributeValue.builder().s("client-42").build());
        assertThat(item).doesNotContainKey("consentedAt");
    }

    @Test
    void purposeSpecificFieldsCannotBeMixed() {
        // disconnect with consentedAt set
        assertThatThrownBy(() -> new HandoffRecord("a".repeat(64), account, "b".repeat(64), 1L, 61L, 91L,
                1L, "client", "disconnect", "key", "uid", null))
                .isInstanceOf(IllegalArgumentException.class);
        // login_bridge with disconnect fields
        assertThatThrownBy(() -> new HandoffRecord("a".repeat(64), account, "b".repeat(64), 1L, 61L, 91L,
                1L, "client", "login_bridge", "key", null, "read write"))
                .isInstanceOf(IllegalArgumentException.class);
        // disconnect without interactionUid
        assertThatThrownBy(() -> new HandoffRecord("a".repeat(64), account, "b".repeat(64), 1L, 61L, 91L,
                0L, "client", "disconnect", null, "uid", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
