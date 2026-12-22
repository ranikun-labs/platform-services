package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.Audit;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.GrantMode;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.ResolveOutcome;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoAccountStatusStoreAdapterTest {

    private static final long NOW = 1_800_000_000L;
    private final UUID account = UUID.randomUUID();
    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final DynamoAccountStatusStoreAdapter adapter =
            new DynamoAccountStatusStoreAdapter(dynamo, "acct-status", "identity", clock);

    private static CancellationReason reason(String code) {
        return CancellationReason.builder().code(code).build();
    }

    private static TransactionCanceledException canceled(String... codes) {
        return (TransactionCanceledException) TransactionCanceledException.builder()
                .message("canceled")
                .cancellationReasons(java.util.Arrays.stream(codes).map(DynamoAccountStatusStoreAdapterTest::reason).toList())
                .build();
    }

    @Test
    void readIsConsistentAndMapsDevAiCopy() {
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "accountStatus", s("ACTIVE"), "version", n(4), "devAiAccess", s("REVOKED"),
                "mcpRevokedAfter", n(900))).build());

        AccountStatusMirror row = adapter.read(account).orElseThrow();
        assertThat(row.devAiAccess()).isEqualTo("REVOKED");
        assertThat(row.mcpRevokedAfter()).isEqualTo(900L);
        assertThat(row.revokedAfter()).isNull();
    }

    @Test
    void malformedRowFailsClosed() {
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(Map.of(
                "accountStatus", s("MAYBE"), "version", n(4))).build());

        assertThatThrownBy(() -> adapter.read(account)).isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void transitionIsOneUpdatePlusAuditPutInOneTransaction() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        AccountStatusMirror expected = new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, 500L);

        WriteResult result = adapter.transition(account, expected, AccountStatus.SUSPENDED, 4, 600L, 600L,
                new Audit("BLOCK", Instant.ofEpochSecond(NOW)));

        assertThat(result).isEqualTo(WriteResult.COMMITTED);
        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        List<TransactWriteItem> items = captor.getValue().transactItems();
        assertThat(items).hasSize(2);

        var update = items.get(0).update();
        assertThat(update.tableName()).isEqualTo("acct-status");
        assertThat(update.updateExpression()).isEqualTo("REMOVE #um SET #s = :st, #v = :newV, #ra = :ra, #mra = :mra, #u = :now");
        assertThat(update.conditionExpression()).isEqualTo(
                "#v = :readV AND attribute_not_exists(#ra) AND (attribute_not_exists(#mra) OR #mra = :readMRA)");
        assertThat(update.expressionAttributeValues()).containsKeys(":readMRA", ":newV", ":readV");

        var audit = items.get(1).put();
        assertThat(audit.tableName()).isEqualTo("identity");
        assertThat(audit.conditionExpression()).isEqualTo("attribute_not_exists(#pk)");
        assertThat(audit.item().get("pk").s()).isEqualTo("ACCT#" + account);
        assertThat(audit.item().get("sk").s()).startsWith("AUDIT#");
        assertThat(captor.getValue().clientRequestToken()).isNotBlank();
    }

    @Test
    void transitionConditionFailureIsReportedNotThrown() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"));

        assertThat(adapter.transition(account, new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null),
                AccountStatus.SUSPENDED, 4, NOW, NOW, new Audit("BLOCK", Instant.ofEpochSecond(NOW))))
                .isEqualTo(WriteResult.CONDITION_FAILED);
    }

    @Test
    void revokeUpdatesOnlyDevAiAndMcpMarkerWithExactCondition() {
        AccountStatusMirror expected = new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, 500L, "GRANTED");

        assertThat(adapter.revokeDevAi(account, expected, 6, NOW)).isEqualTo(WriteResult.COMMITTED);

        ArgumentCaptor<UpdateItemRequest> captor = ArgumentCaptor.forClass(UpdateItemRequest.class);
        verify(dynamo).updateItem(captor.capture());
        UpdateItemRequest request = captor.getValue();
        assertThat(request.updateExpression()).isEqualTo("REMOVE #um SET #d = :revoked, #v = :newV, #mra = :newMRA, #u = :now");
        assertThat(request.conditionExpression())
                .isEqualTo("#v = :readV AND (attribute_not_exists(#mra) OR #mra = :readMRA)");
        assertThat(request.updateExpression()).doesNotContain("accountStatus").doesNotContain("revokedAfter");
    }

    @Test
    void revokeConditionFailureIsReported() {
        doThrow(ConditionalCheckFailedException.builder().message("no").build())
                .when(dynamo).updateItem(any(UpdateItemRequest.class));

        assertThat(adapter.revokeDevAi(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null), 6, NOW))
                .isEqualTo(WriteResult.CONDITION_FAILED);
    }

    @Test
    void automaticGrantRefusesRevokedAndChecksPendingInSameTransaction() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(adapter.grantDevAi(account, 2, 3, GrantMode.AUTOMATIC)).isEqualTo(WriteResult.COMMITTED);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        List<TransactWriteItem> items = captor.getValue().transactItems();
        assertThat(items.get(0).update().conditionExpression())
                .isEqualTo("#v = :readV AND #s = :active AND attribute_not_exists(#d)");
        assertThat(items.get(0).update().updateExpression()).isEqualTo("REMOVE #um SET #d = :granted, #v = :newV, #u = :now");
        var pending = items.get(1).conditionCheck();
        assertThat(pending.tableName()).isEqualTo("identity");
        assertThat(pending.key().get("pk").s()).isEqualTo("REVOKE_PENDING#" + account);
        assertThat(pending.key().get("sk").s()).isEqualTo("REVOKE");
        assertThat(pending.conditionExpression()).isEqualTo("attribute_not_exists(#pk) OR attribute_exists(#res)");
        assertThat(pending.expressionAttributeNames()).containsEntry("#res", "resolvedAt");
    }

    @Test
    void operatorRegrantRequiresRevokedAndNeverUsesAutomaticCondition() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        adapter.grantDevAi(account, 6, 7, GrantMode.OPERATOR_REGRANT);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        var update = captor.getValue().transactItems().get(0).update();
        assertThat(update.conditionExpression()).isEqualTo("#v = :readV AND #s = :active AND #d = :revoked");
        assertThat(update.expressionAttributeValues()).containsEntry(":revoked", s("REVOKED"));
    }

    @Test
    void grantTransactionFailureIsDeniedWhenPendingIsOpen() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None", "ConditionalCheckFailed"));

        assertThat(adapter.grantDevAi(account, 2, 3, GrantMode.AUTOMATIC)).isEqualTo(WriteResult.PENDING_OPEN);
    }

    @Test
    void accountConditionFailureIsDistinctFromPendingMarkDenial() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"));

        assertThat(adapter.grantDevAi(account, 2, 3, GrantMode.AUTOMATIC)).isEqualTo(WriteResult.CONDITION_FAILED);
    }

    @Test
    void grantStorageFailureIsNotSwallowed() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkException.builder().message("timeout").build());

        assertThatThrownBy(() -> adapter.grantDevAi(account, 2, 3, GrantMode.AUTOMATIC))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void operatorRevokeCommitsRevokeAndAuditInOneTransaction() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        Audit audit = new Audit("DEV_AI_REVOKE", Instant.ofEpochSecond(NOW), "arn:aws:sts::123456789012:role/ops", "사유");

        assertThat(adapter.revokeDevAiByOperator(account,
                new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"), 6, NOW, audit))
                .isEqualTo(WriteResult.COMMITTED);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        List<TransactWriteItem> items = captor.getValue().transactItems();
        assertThat(items).hasSize(2);
        var update = items.get(0).update();
        assertThat(update.tableName()).isEqualTo("acct-status");
        assertThat(update.updateExpression()).isEqualTo("REMOVE #um SET #d = :revoked, #v = :newV, #mra = :newMRA, #u = :now");
        assertThat(update.expressionAttributeNames()).containsEntry("#um", "updatedAtMicros");
        assertThat(update.conditionExpression())
                .isEqualTo("#d = :granted AND #v = :readV AND attribute_not_exists(#mra)");
        var put = items.get(1).put();
        assertThat(put.tableName()).isEqualTo("identity");
        assertThat(put.item().get("pk").s()).isEqualTo("ACCT#" + account);
        assertThat(put.item().get("sk").s()).startsWith(String.format("AUDIT#%010d#", NOW));
        assertThat(put.item().get("action").s()).isEqualTo("DEV_AI_REVOKE");
        assertThat(put.item().get("actor").s()).isEqualTo("arn:aws:sts::123456789012:role/ops");
        assertThat(put.item().get("reason").s()).isEqualTo("사유");
        assertThat(put.item()).doesNotContainKey("email");
    }

    @Test
    void operatorRevokeConditionFailureWritesNothingAndReportsNotCommitted() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"));
        Audit audit = new Audit("DEV_AI_REVOKE", Instant.ofEpochSecond(NOW), "arn:aws:sts::123456789012:role/ops", "사유");

        assertThat(adapter.revokeDevAiByOperator(account,
                new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"), 6, NOW, audit))
                .isEqualTo(WriteResult.CONDITION_FAILED);
    }

    @Test
    void markPendingCreatesItemAndReopensResolvedOne() {
        doThrow(ConditionalCheckFailedException.builder().message("exists").build())
                .when(dynamo).putItem(any(PutItemRequest.class));

        adapter.markRevokePending(account);

        ArgumentCaptor<software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest> update =
                ArgumentCaptor.forClass(UpdateItemRequest.class);
        verify(dynamo).updateItem(update.capture());
        assertThat(update.getValue().updateExpression()).isEqualTo("REMOVE #res SET #ca = :now");
        assertThat(update.getValue().conditionExpression()).isEqualTo("attribute_exists(#res)");
        assertThat(update.getValue().key().get("pk").s()).isEqualTo("REVOKE_PENDING#" + account);
    }

    @Test
    void markPendingWriteFailureIsStorageFailure() {
        doThrow(SdkException.builder().message("down").build()).when(dynamo).putItem(any(PutItemRequest.class));

        assertThatThrownBy(() -> adapter.markRevokePending(account))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void resolveIsOneTransactionThatChecksRevokedAndObservedVersionFirst() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(adapter.resolveRevokePending(account, 6)).isEqualTo(ResolveOutcome.RESOLVED);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        List<TransactWriteItem> items = captor.getValue().transactItems();
        var check = items.get(0).conditionCheck();
        assertThat(check.tableName()).isEqualTo("acct-status");
        assertThat(check.conditionExpression()).isEqualTo("#d = :revoked AND #v = :obsV");
        assertThat(check.expressionAttributeValues()).containsEntry(":obsV", n(6));
        var update = items.get(1).update();
        assertThat(update.tableName()).isEqualTo("identity");
        assertThat(update.key().get("pk").s()).isEqualTo("REVOKE_PENDING#" + account);
        assertThat(update.updateExpression()).isEqualTo("SET #res = :now");
        assertThat(update.conditionExpression()).isEqualTo("attribute_exists(#pk) AND attribute_not_exists(#res)");
    }

    @Test
    void resolveReportsKeptOpenWhenAccountMovedOnAndAlreadyClosedWhenRowIsDone() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"))
                .thenThrow(canceled("None", "ConditionalCheckFailed"));

        assertThat(adapter.resolveRevokePending(account, 5)).isEqualTo(ResolveOutcome.KEPT_OPEN);
        assertThat(adapter.resolveRevokePending(account, 5)).isEqualTo(ResolveOutcome.ALREADY_CLOSED);
    }

    @Test
    void resolveConflictLeavesMarkOpen() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("busy").build());

        assertThat(adapter.resolveRevokePending(account, 5)).isEqualTo(ResolveOutcome.KEPT_OPEN);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
