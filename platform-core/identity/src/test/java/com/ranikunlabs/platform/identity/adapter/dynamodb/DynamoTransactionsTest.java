package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoTransactionsTest {

    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final DynamoTransactions transactions = new DynamoTransactions(dynamo, 0);

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static TransactWriteItem okPut() {
        return DynamoTransactions.put("t", Map.of("pk", s("A")), "attribute_not_exists(#pk)",
                Map.of("#pk", "pk"), Map.of());
    }

    private static TransactionCanceledException canceled(String... codes) {
        List<CancellationReason> reasons = java.util.Arrays.stream(codes)
                .map(code -> CancellationReason.builder().code(code).build())
                .toList();
        return (TransactionCanceledException) TransactionCanceledException.builder()
                .message("canceled")
                .cancellationReasons(reasons)
                .build();
    }

    @Test
    void placeholdersMustMatchNamesAndValuesOneToOne() {
        // 값 자리표시자가 빠짐
        assertThatThrownBy(() -> DynamoTransactions.requireMatchingPlaceholders(
                Map.of("#a", "a"), Map.of(), "#a = :v"))
                .isInstanceOf(IllegalArgumentException.class);
        // 쓰지 않는 이름이 남음
        assertThatThrownBy(() -> DynamoTransactions.requireMatchingPlaceholders(
                Map.of("#a", "a", "#b", "b"), Map.of(), "#a = :v"))
                .isInstanceOf(IllegalArgumentException.class);
        // 정확히 일치하면 통과
        DynamoTransactions.requireMatchingPlaceholders(
                Map.of("#a", "a"), Map.of(":v", s("1")), "#a = :v");
    }

    @Test
    void updateAndCheckAreValidatedBeforeAnyRequestIsSent() {
        assertThatThrownBy(() -> DynamoTransactions.update("t", Map.of("pk", s("A")),
                "SET #a = :v", "attribute_exists(#a)", Map.of("#a", "a"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamoTransactions.check("t", Map.of("pk", s("A")),
                "attribute_exists(#a)", Map.of("#a", "a", "#z", "z"), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void committedWhenDynamoAccepts() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(transactions.execute(List.of(okPut()), "tok")).isInstanceOf(DynamoTransactions.Committed.class);
    }

    @Test
    void conditionFailureIsMappedByIndexNotByRereading() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None", "ConditionalCheckFailed", "None"));

        DynamoTransactions.Outcome outcome = transactions.execute(
                List.of(okPut(), okPut(), okPut()), "tok");
        assertThat(outcome).isEqualTo(new DynamoTransactions.ConditionFailed(1));
    }

    @Test
    void conflictReasonIsReportedAsConflictOnly() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None", "TransactionConflict"));

        assertThat(transactions.execute(List.of(okPut(), okPut()), "tok"))
                .isInstanceOf(DynamoTransactions.Conflict.class);
    }

    @Test
    void transactionConflictExceptionIsConflict() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("busy").build());

        assertThat(transactions.execute(List.of(okPut()), "tok")).isInstanceOf(DynamoTransactions.Conflict.class);
    }

    @Test
    void reasonsThatDoNotMatchTheRequestFailClosed() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed"));

        assertThatThrownBy(() -> transactions.execute(List.of(okPut(), okPut()), "tok"))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void otherCancellationReasonsAreStorageFailures() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ProvisionedThroughputExceeded"));

        assertThatThrownBy(() -> transactions.execute(List.of(okPut()), "tok"))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void sdkFailureIsStorageFailureWithoutRetry() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkException.builder().message("timeout").build());

        assertThatThrownBy(() -> transactions.execute(List.of(okPut()), "tok"))
                .isInstanceOf(AccountStatusStoreException.class);
        verify(dynamo, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void retryReusesTheSameTokenAndStopsAtTheLimit() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("busy").build());

        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(List.of(okPut()), "same-token");

        assertThat(outcome).isInstanceOf(DynamoTransactions.Conflict.class);
        verify(dynamo, times(DynamoTransactions.MAX_CONFLICT_ATTEMPTS))
                .transactWriteItems(argThatHasToken("same-token"));
    }

    @Test
    void retrySucceedsAfterTransientConflict() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("busy").build())
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(transactions.executeWithRetry(List.of(okPut()), "tok"))
                .isInstanceOf(DynamoTransactions.Committed.class);
        verify(dynamo, times(2)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    private static TransactWriteItemsRequest argThatHasToken(String token) {
        return org.mockito.ArgumentMatchers.argThat(request -> request != null && token.equals(request.clientRequestToken()));
    }

    /**
     * 빈 ExpressionAttributeValues 맵은 실제 DynamoDB가 거부한다(RPL-446 실제 엔진 시험 실패 원인).
     * 식이 값을 쓰지 않으면 요청 필드를 아예 만들지 않아야 한다. hasX()는 필드가 설정됐는지 본다.
     */
    @Test
    void emptyValuesMapIsOmittedFromCheckRequest() {
        var check = DynamoTransactions.check("t", Map.of("pk", s("A")), "attribute_not_exists(#pk)",
                Map.of("#pk", "pk"), Map.of()).conditionCheck();

        assertThat(check.hasExpressionAttributeValues()).isFalse();
        assertThat(check.hasExpressionAttributeNames()).isTrue();
    }

    @Test
    void emptyValuesMapIsOmittedFromPutRequest() {
        var put = DynamoTransactions.put("t", Map.of("pk", s("A")), "attribute_not_exists(#pk)",
                Map.of("#pk", "pk"), Map.of()).put();

        assertThat(put.hasExpressionAttributeValues()).isFalse();
        assertThat(put.hasExpressionAttributeNames()).isTrue();
    }

    @Test
    void nonEmptyValuesMapIsKeptOnUpdateRequest() {
        var update = DynamoTransactions.update("t", Map.of("pk", s("A")), "SET #v = :v",
                "attribute_exists(#pk)", Map.of("#v", "value", "#pk", "pk"), Map.of(":v", s("x"))).update();

        assertThat(update.hasExpressionAttributeValues()).isTrue();
        assertThat(update.expressionAttributeValues()).containsEntry(":v", s("x"));
    }
}
