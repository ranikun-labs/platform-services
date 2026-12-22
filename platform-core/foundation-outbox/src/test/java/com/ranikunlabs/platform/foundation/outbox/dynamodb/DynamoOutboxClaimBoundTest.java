package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

/**
 * Docker 없이 도는 claim 상한·격리 시험.
 *
 * <p>DynamoDB 전용이다. 인메모리 어댑터는 페이지도 깨진 항목도 만들지 않으므로 같은 계약을 표현할 수 없어
 * TCK에 올리지 않는다. 가짜 색인({@link FakeIndex})은 claim이 쓰는 SET 갱신과 페이지 커서만 흉내 낸다.
 * 조건식은 시험이 요청 본문으로 따로 확인한다(단일 스레드 시험이므로 조건은 항상 참이다).
 */
class DynamoOutboxClaimBoundTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));

    // ---- 가짜 색인 ----------------------------------------------------------------------------

    /** 한 샤드(DUE#0)만 쓰는 최소 색인. 질의는 gsi_sk 순서와 LastEvaluatedKey를 흉내 낸다. */
    private static final class FakeIndex {
        final List<Map<String, AttributeValue>> items = new ArrayList<>();

        QueryResponse query(QueryRequest request) {
            String bound = request.expressionAttributeValues().get(":bound").s();
            List<Map<String, AttributeValue>> matching = new ArrayList<>();
            for (Map<String, AttributeValue> item : items) {
                if (str(item, "gsi_pk").equals("DUE#0") && str(item, "gsi_sk").compareTo(bound) <= 0) {
                    matching.add(item);
                }
            }
            matching.sort(Comparator.comparing(item -> str(item, "gsi_sk")));
            if (request.hasExclusiveStartKey()) {
                String after = request.exclusiveStartKey().get("gsi_sk").s();
                matching.removeIf(item -> str(item, "gsi_sk").compareTo(after) <= 0);
            }
            int limit = request.limit();
            List<Map<String, AttributeValue>> page = new ArrayList<>(matching.subList(0, Math.min(limit, matching.size())));
            QueryResponse.Builder response = QueryResponse.builder().items(page);
            if (matching.size() > limit) {
                Map<String, AttributeValue> last = page.get(page.size() - 1);
                response.lastEvaluatedKey(Map.of(
                        "pk", last.get("pk"), "sk", last.get("sk"),
                        "gsi_pk", last.get("gsi_pk"), "gsi_sk", last.get("gsi_sk")));
            }
            return response.build();
        }

        /** SET 갱신만 적용한다(claim 경로의 쓰기 모양). */
        void apply(TransactWriteItemsRequest request) {
            for (TransactWriteItem write : request.transactItems()) {
                Update update = write.update();
                if (update == null) {
                    continue;
                }
                Map<String, AttributeValue> target = null;
                for (Map<String, AttributeValue> item : items) {
                    if (item.get("pk").equals(update.key().get("pk"))) {
                        target = item;
                    }
                }
                if (target == null) {
                    throw new IllegalStateException("no item for update");
                }
                String assignments = update.updateExpression().substring("SET ".length());
                for (String assignment : assignments.split(", ")) {
                    String[] parts = assignment.split(" = ");
                    target.put(update.expressionAttributeNames().get(parts[0]),
                            update.expressionAttributeValues().get(parts[1]));
                }
            }
        }

        private static String str(Map<String, AttributeValue> item, String key) {
            return item.get(key).s();
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    /** 정상 항목. due 순서는 index로 정해서 gsi_sk가 입력 순서와 같게 한다. */
    private static Map<String, AttributeValue> valid(String id, int index) {
        String due = String.format("2026-12-21T23:00:%02d.000Z", index);
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s("OUTBOX#" + id));
        item.put("sk", s("META"));
        item.put("event_id", s(id));
        item.put("event_type", s("notification.requested"));
        item.put("partition_key", s("account-1"));
        item.put("payload", s("{}"));
        item.put("created_at", s("2026-12-21T23:00:00.000Z"));
        item.put("status", s("PENDING"));
        item.put("attempt", n(0));
        item.put("fence", n(0));
        item.put("due_at", s(due));
        item.put("gsi_pk", s("DUE#0"));
        item.put("gsi_sk", s(due + "#" + id));
        return item;
    }

    /** 깨진 항목: payload가 없어 역직렬화에 실패한다. */
    private static Map<String, AttributeValue> broken(String id, int index) {
        Map<String, AttributeValue> item = valid(id, index);
        item.remove("payload");
        return item;
    }

    private static final class RecordingObserver implements DynamoOutboxAdapter.OutboxObserver {
        final List<String> skipped = new ArrayList<>();
        final List<String> quarantineFailed = new ArrayList<>();
        final List<String> limits = new ArrayList<>();

        @Override
        public void itemSkipped(String key, RuntimeException cause) {
            skipped.add(key);
        }

        @Override
        public void quarantineFailed(String key, RuntimeException cause) {
            quarantineFailed.add(key);
        }

        @Override
        public void pageLimitReached(int pagesRead, int claimedSoFar) {
            limits.add(pagesRead + "/" + claimedSoFar);
        }

        @Override
        public void claimStopped(RuntimeException cause, int claimedSoFar) {
        }
    }

    private static DynamoDbClient clientOver(FakeIndex index) {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> index.query(invocation.getArgument(0)));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class))).thenAnswer(invocation -> {
            index.apply(invocation.getArgument(0));
            return TransactWriteItemsResponse.builder().build();
        });
        return client;
    }

    // ---- 상한 ---------------------------------------------------------------------------------

    @Test
    void pageCapReturnsTheLeasesAlreadyTakenAndLeavesTheRestForTheNextCall() {
        // 한 페이지는 3건이다. 1페이지: 정상 1 + 깨진 2. 2페이지: 깨진 2 + 정상 1. 상한 2페이지에서 끊는다.
        FakeIndex index = new FakeIndex();
        index.items.add(valid("V1", 1));
        index.items.add(broken("C1", 2));
        index.items.add(broken("C2", 3));
        index.items.add(broken("C3", 4));
        index.items.add(broken("C4", 5));
        index.items.add(valid("V2", 6));
        index.items.add(valid("V3", 7));
        RecordingObserver recording = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                recording, 2);

        List<ClaimedEvent> first = adapter.claimDue(NOW, 3, "relay-1");

        assertThat(first).extracting(ClaimedEvent::eventId).containsExactly("V1", "V2");
        assertThat(recording.limits).containsExactly("2/2");
        assertThat(recording.skipped).containsExactly("OUTBOX#C1", "OUTBOX#C2", "OUTBOX#C3", "OUTBOX#C4");

        List<ClaimedEvent> second = adapter.claimDue(NOW, 3, "relay-1");

        assertThat(second).extracting(ClaimedEvent::eventId).containsExactly("V3");
    }

    @Test
    void corruptItemsBeyondTheCapDoNotStarveTheHealthyItemBehindThem() {
        // 앞쪽 깨진 건 4개가 상한 2페이지(한 페이지 2건)를 모두 쓴다. 첫 호출은 비어 있다.
        // 격리된 항목은 색인에서 빠지므로 다음 호출이 뒤쪽 정상 건에 닿는다.
        FakeIndex index = new FakeIndex();
        for (int i = 1; i <= 4; i++) {
            index.items.add(broken("C" + i, i));
        }
        index.items.add(valid("V1", 5));
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                observer, 2);

        assertThat(adapter.claimDue(NOW, 2, "relay-1")).isEmpty();
        assertThat(observer.limits).containsExactly("2/0");

        assertThat(adapter.claimDue(NOW, 2, "relay-1")).extracting(ClaimedEvent::eventId).containsExactly("V1");
        assertThat(observer.limits).containsExactly("2/0");
    }

    @Test
    void theCapIsNotReportedWhenTheCallFinishesBeforeReachingIt() {
        FakeIndex index = new FakeIndex();
        index.items.add(valid("V1", 1));
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                observer, 5);

        assertThat(adapter.claimDue(NOW, 10, "relay-1")).extracting(ClaimedEvent::eventId).containsExactly("V1");
        assertThat(observer.limits).isEmpty();
    }

    @Test
    void aZeroOrNegativeCapIsRejectedAtConstruction() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        RecordingObserver observer = new RecordingObserver();

        assertThatThrownBy(() -> new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxPagesPerClaim");
        assertThatThrownBy(() -> new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer, -3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DynamoOutboxAdapter.DEFAULT_MAX_PAGES_PER_CLAIM).isEqualTo(10);
    }

    // ---- 격리 ---------------------------------------------------------------------------------

    @Test
    void theQuarantineWriteMovesOnlyTheIndexKeyAndGuardsOnTheSnapshotRead() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> broken = broken("C1", 1);
        broken.remove("due_at"); // 읽은 시점에 due_at이 없었던 항목. 조건은 "없음"을 확인해야 한다.
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().items(List.of(broken)).build());
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new RecordingObserver());

        adapter.claimDue(NOW, 10, "relay-1");

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(client).transactWriteItems(captor.capture());
        Update update = captor.getValue().transactItems().get(0).update();
        assertThat(update.updateExpression()).isEqualTo("SET #qgp = :qp, #qgs = :qs");
        assertThat(update.expressionAttributeNames()).containsEntry("#qgp", "gsi_pk").containsEntry("#qgs", "gsi_sk");
        assertThat(update.expressionAttributeValues()).containsEntry(":qp", s("QUARANTINE"));
        assertThat(update.conditionExpression())
                .contains("attribute_exists(#pk)")
                .contains("#g0 = :g0")          // gsi_pk 읽은 값
                .contains("#g1 = :g1")          // gsi_sk 읽은 값
                .contains("#g2 = :g2")          // status
                .contains("attribute_not_exists(#g5)"); // due_at은 읽을 때 없었다
        assertThat(update.updateExpression()).doesNotContain("REMOVE").doesNotContain("payload");
    }

    @Test
    void aFailedQuarantineWriteIsReportedAndTheClaimContinues() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("BROKEN", 1), valid("OK", 2))).build());
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkClientException.create("simulated quarantine failure"))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("OK");
        assertThat(observer.skipped).containsExactly("OUTBOX#BROKEN");
        assertThat(observer.quarantineFailed).containsExactly("OUTBOX#BROKEN");
    }

    @Test
    void aGuardMismatchLeavesTheItemAloneWithoutAFailureReport() {
        // 다른 워커가 먼저 바꿔 조건이 어긋났다. 쓰지 않고, 실패로도 세지 않는다. 다음 claim이 다시 판단한다.
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("BROKEN", 1), valid("OK", 2))).build());
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionCanceledException.builder()
                        .cancellationReasons(CancellationReason.builder().code("ConditionalCheckFailed").build())
                        .build())
                .thenReturn(TransactWriteItemsResponse.builder().build());
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("OK");
        assertThat(observer.quarantineFailed).isEmpty();
    }

    @Test
    void theOperatorListingPagesQuarantinedKeysWithTheDeadCursorRule() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> lastKey = Map.of("pk", s("OUTBOX#Q1"), "sk", s("META"),
                "gsi_pk", s("QUARANTINE"), "gsi_sk", s("2026-12-22T00:00:00.000Z#Q1"));
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("Q1", 1))).lastEvaluatedKey(lastKey).build());
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new RecordingObserver());

        DynamoOutboxAdapter.QuarantinedPage page = adapter.listQuarantined(null, 5);

        assertThat(page.keys()).containsExactly("OUTBOX#Q1");
        assertThat(page.nextCursor()).isEqualTo("2026-12-22T00:00:00.000Z#Q1");
        verify(client).query(ArgumentMatchers.argThat((QueryRequest r) ->
                r.expressionAttributeValues().get(":q").s().equals("QUARANTINE")
                        && !r.hasExclusiveStartKey()));
        verify(client, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }
}
