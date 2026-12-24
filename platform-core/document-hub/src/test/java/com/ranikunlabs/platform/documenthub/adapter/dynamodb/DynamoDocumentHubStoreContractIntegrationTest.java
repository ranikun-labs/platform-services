package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStoreContractTest;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 저장 계약 시험 전체를 실제 엔진에서 통과하는지 확인한다.
 *
 * <p>로컬 엔진은 거래 충돌을 거의 만들지 않는다. 그래서 거래가 겹칠 때 일부를 충돌로 바꾸고 일부는 반영한 뒤 응답을 버린다.
 * 하나씩 보내는 거래에는 끼어들지 않는다.
 */
@Tag("real-engine")
class DynamoDocumentHubStoreContractIntegrationTest extends DocumentHubStoreContractTest {

    private static final AtomicInteger CONTENDED = new AtomicInteger();

    private final AtomicInteger inFlight = new AtomicInteger();
    private final DocumentHubStore store = new DynamoDocumentHubStore(
            LocalDocumentHubTable.around(this::contend), LocalDocumentHubTable.NAME);

    private Object contend(String operation, Object request, Callable<Object> engine) throws Exception {
        if (!(request instanceof TransactWriteItemsRequest transaction)) {
            return engine.call();
        }
        try {
            int turn = inFlight.incrementAndGet() > 1 ? CONTENDED.incrementAndGet() % 10 : 0;
            if (turn >= 4) {
                throw TransactionCanceledException.builder().cancellationReasons(transaction.transactItems().stream()
                        .map(item -> CancellationReason.builder().code("TransactionConflict").build()).toList())
                        .build();
            }
            Object response = engine.call();
            if (turn >= 2) {
                throw SdkClientException.create("response lost");
            }
            return response;
        } finally {
            inFlight.decrementAndGet();
        }
    }

    @Override
    protected DocumentHubStore store() {
        return store;
    }

    @Override
    protected void close(AccountId accountId) {
        LocalDocumentHubTable.close(accountId);
    }

    @Override
    protected boolean mayRejectUnderContention() {
        return true;
    }

    /** 끼워 넣은 충돌이 실제로 일어나지 않으면 이 시험은 몰린 상황을 확인하지 못한다. */
    @AfterAll
    static void contentionReallyHappened() {
        assertThat(CONTENDED.get()).isGreaterThan(100);
    }
}
