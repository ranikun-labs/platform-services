package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusMirrorAdapter;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentCaptor.forClass;

class DynamoAccountStatusMirrorAdapterTest {

    private final UUID account = UUID.randomUUID();
    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
    private final DynamoAccountStatusMirrorAdapter adapter =
            new DynamoAccountStatusMirrorAdapter(dynamo, "test-account-status", clock);

    @Test
    void readIsStronglyConsistent() {
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());

        assertThat(adapter.read(account)).isEmpty();
        var captor = forClass(GetItemRequest.class);
        verify(dynamo).getItem(captor.capture());
        assertThat(captor.getValue().consistentRead()).isTrue();
    }

    @Test
    void createUsesAttributeNotExistsAndNeverWritesTtl() {
        assertThat(adapter.createIfAbsent(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, null, null))).isTrue();

        var captor = forClass(PutItemRequest.class);
        verify(dynamo).putItem(captor.capture());
        assertThat(captor.getValue().conditionExpression()).isEqualTo("attribute_not_exists(#k)");
        assertThat(captor.getValue().item()).doesNotContainKey("ttl");
    }

    @Test
    void replaceConditionsOnVersionAndMarkersAndNeverWritesTtl() {
        AccountStatusMirror expected = new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, 500L);
        AccountStatusMirror next = new AccountStatusMirror(AccountStatus.SUSPENDED, 2, 600L, 600L);

        assertThat(adapter.replaceIfUnchanged(account, expected, next)).isTrue();

        var captor = forClass(UpdateItemRequest.class);
        verify(dynamo).updateItem(captor.capture());
        UpdateItemRequest request = captor.getValue();
        assertThat(request.conditionExpression())
                .isEqualTo("#v = :readV AND attribute_not_exists(#ra) AND (attribute_not_exists(#mra) OR #mra = :readMRA)");
        assertThat(request.updateExpression()).doesNotContain("ttl");
        assertThat(request.expressionAttributeNames().values()).doesNotContain("ttl");
    }

    @Test
    void activateOnlyFromSuspendedAtOrBeforeExpectedVersionAndNeverTouchesMarkers() {
        assertThat(adapter.activateIfSuspendedAtOrBefore(account, 3)).isTrue();

        var captor = forClass(UpdateItemRequest.class);
        verify(dynamo).updateItem(captor.capture());
        assertThat(captor.getValue().conditionExpression()).isEqualTo("#s = :suspended AND #v <= :expV");
        assertThat(captor.getValue().updateExpression()).doesNotContain("revokedAfter").doesNotContain("mcpRevokedAfter");
    }

    @Test
    void conditionalFailuresReturnFalseWhileStorageFailuresAreFailClosed() {
        doThrow(ConditionalCheckFailedException.builder().message("no").build())
                .when(dynamo).putItem(any(PutItemRequest.class));
        assertThat(adapter.createIfAbsent(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, null, null))).isFalse();

        doThrow(ProvisionedThroughputExceededException.builder().message("throttled").build())
                .when(dynamo).getItem(any(GetItemRequest.class));
        assertThatThrownBy(() -> adapter.read(account)).isInstanceOf(AccountStatusStoreException.class);

        doThrow(SdkException.builder().message("timeout").build())
                .when(dynamo).updateItem(any(UpdateItemRequest.class));
        assertThatThrownBy(() -> adapter.activateIfSuspendedAtOrBefore(account, 1))
                .isInstanceOf(AccountStatusStoreException.class);
    }
}
