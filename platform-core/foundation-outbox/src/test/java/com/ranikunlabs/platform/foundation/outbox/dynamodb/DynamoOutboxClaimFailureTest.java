package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.TransactionStoreException;
import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Docker 없이 도는 claim 실패 시험. 가짜 클라이언트가 N번째 트랜잭션 쓰기에서 실패한다.
 * 이미 임대한 건을 잃지 않는지(부분 결과 반환), 깨진 항목 한 건이 나머지를 막지 않는지, 한 건도 못 얻었으면 실패를 알리는지 본다.
 */
class DynamoOutboxClaimFailureTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));

    /** 기록 관측자. 건너뛴 항목과 중단된 claim을 모은다. */
    private static final class RecordingObserver implements DynamoOutboxAdapter.OutboxObserver {
        final List<String> skipped = new ArrayList<>();
        final List<Integer> stoppedWithClaimed = new ArrayList<>();

        @Override
        public void itemSkipped(String key, RuntimeException cause) {
            skipped.add(key);
        }

        @Override
        public void quarantineFailed(String key, RuntimeException cause) {
        }

        @Override
        public void pageLimitReached(int pagesRead, int claimedSoFar) {
        }

        @Override
        public void claimStopped(RuntimeException cause, int claimedSoFar) {
            stoppedWithClaimed.add(claimedSoFar);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    /** 정상 항목 모양(claim이 읽을 수 있는 필드 전부). payload가 null이면 깨진 항목이다. */
    private static Map<String, AttributeValue> item(String id, String payload) {
        Map<String, AttributeValue> item = new java.util.HashMap<>();
        item.put("pk", s("OUTBOX#" + id));
        item.put("sk", s("META"));
        item.put("event_id", s(id));
        item.put("event_type", s("notification.requested"));
        item.put("partition_key", s("account-1"));
        if (payload != null) {
            item.put("payload", s(payload));
        }
        item.put("created_at", s("2026-12-21T23:00:00.000Z"));
        item.put("status", s("PENDING"));
        item.put("attempt", n(0));
        item.put("fence", n(0));
        item.put("due_at", s("2026-12-21T23:00:00.000Z"));
        item.put("gsi_pk", s("DUE#0"));
        item.put("gsi_sk", s("2026-12-21T23:00:00.000Z#" + id));
        return item;
    }

    private static DynamoDbClient clientReturning(List<Map<String, AttributeValue>> items) {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class)))
                .thenReturn(QueryResponse.builder().items(items).build());
        return client;
    }

    @Test
    void failureAfterSomeLeasesReturnsTheLeasedEventsInsteadOfLosingThem() {
        DynamoDbClient client = clientReturning(List.of(item("EV-A", "{}"), item("EV-B", "{}")));
        // 첫 번째 임대는 커밋되고, 두 번째 쓰기가 저장소 오류로 실패한다.
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build())
                .thenThrow(SdkClientException.create("simulated write failure"));
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("EV-A");
        assertThat(observer.stoppedWithClaimed).containsExactly(1);
    }

    @Test
    void failureBeforeAnyLeaseIsReportedToTheCaller() {
        DynamoDbClient client = clientReturning(List.of(item("EV-A", "{}")));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkClientException.create("simulated write failure"));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new RecordingObserver());

        assertThatThrownBy(() -> adapter.claimDue(NOW, 10, "relay-1"))
                .isInstanceOf(TransactionStoreException.class);
    }

    @Test
    void aBrokenItemIsSkippedAndDoesNotBlockItsNeighbours() {
        // 첫 항목은 payload가 없어 깨졌다. 둘째 항목은 정상이므로 임대돼야 한다.
        DynamoDbClient client = clientReturning(List.of(item("EV-BROKEN", null), item("EV-OK", "{}")));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("EV-OK");
        assertThat(observer.skipped).containsExactly("OUTBOX#EV-BROKEN");
    }
}
