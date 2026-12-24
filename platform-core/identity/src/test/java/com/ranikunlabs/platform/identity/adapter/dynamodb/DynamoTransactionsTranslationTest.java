package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;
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

/**
 * 공통 모듈 위임 뒤에도 Identity 포트 계약이 유지되는지 확인한다(RPL-597).
 * 실패는 AccountStatusStoreException으로 끝나고 원인 예외가 살아 있어야 하며, 조건 실패 인덱스는 그대로여야 한다.
 */
class DynamoTransactionsTranslationTest {

    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final DynamoTransactions transactions = new DynamoTransactions(dynamo, 0);

    private static TransactWriteItem anItem() {
        return DynamoTransactions.put("t", Map.of("pk", AttributeValue.builder().s("A").build()),
                "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of());
    }

    private static TransactionCanceledException canceled(String... codes) {
        List<CancellationReason> reasons = java.util.Arrays.stream(codes)
                .map(code -> CancellationReason.builder().code(code).build())
                .toList();
        return TransactionCanceledException.builder()
                .message("canceled")
                .cancellationReasons(reasons)
                .build();
    }

    @Test
    void 기타_오류는_포트_예외로_바뀌고_원인_예외가_그대로_남는다() {
        SdkClientException timeout = SdkClientException.create("request timed out after sending");
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(timeout);

        assertThatThrownBy(() -> transactions.execute(List.of(anItem()), "token-1"))
                .isInstanceOf(AccountStatusStoreException.class)
                .satisfies(thrown -> {
                    Throwable chain = thrown;
                    boolean found = false;
                    while (chain != null) {
                        if (chain == timeout) {
                            found = true;
                        }
                        chain = chain.getCause();
                    }
                    assertThat(found).as("원인 예외(SDK 예외)가 체인에 남아야 한다").isTrue();
                });
    }

    @Test
    void 결과_불명은_재시도하지_않고_포트_예외로_끝난다() {
        // 응답 없이 끊긴 호출은 결과를 알 수 없다. 같은 요청을 다시 보내지 않고 fail-closed로 끝낸다.
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkClientException.create("connection reset"));

        assertThatThrownBy(() -> transactions.executeWithRetry(List.of(anItem()), "token-2"))
                .isInstanceOf(AccountStatusStoreException.class);
        verify(dynamo, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 조건_실패는_가장_앞선_실패_인덱스를_그대로_돌려준다() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None", "ConditionalCheckFailed", "ConditionalCheckFailed"));

        DynamoTransactions.Outcome outcome = transactions.execute(
                List.of(anItem(), anItem(), anItem()), "token-3");

        assertThat(outcome).isEqualTo(new DynamoTransactions.ConditionFailed(1));
    }

    @Test
    void 충돌은_Conflict로_돌려주고_성공은_Committed로_돌려준다() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("conflict").build())
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(transactions.execute(List.of(anItem()), "token-4"))
                .isEqualTo(new DynamoTransactions.Conflict());
        assertThat(transactions.execute(List.of(anItem()), "token-4"))
                .isEqualTo(new DynamoTransactions.Committed());
    }

    @Test
    void 취소_원인이_요청과_맞지_않으면_포트_예외로_끝난다() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None"));

        assertThatThrownBy(() -> transactions.execute(List.of(anItem(), anItem()), "token-5"))
                .isInstanceOf(AccountStatusStoreException.class);
    }
}
