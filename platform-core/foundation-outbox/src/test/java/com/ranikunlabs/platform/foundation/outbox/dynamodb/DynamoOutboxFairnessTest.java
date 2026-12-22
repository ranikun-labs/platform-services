package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import org.junit.jupiter.api.Test;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Docker 없이 도는 claim 공정성·페이지·관측자 시험.
 * 샤드 기아(앞 샤드 적체), 깨진 항목이 limit을 잠식하는 문제, 관측자 예외가 claim을 깨는 문제를 확인한다.
 */
class DynamoOutboxFairnessTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    /** claim이 읽을 수 있는 정상 항목. payload가 null이면 깨진 항목이다. */
    private static Map<String, AttributeValue> item(String id, String payload, String shardKey) {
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
        item.put("gsi_pk", s(shardKey));
        item.put("gsi_sk", s("2026-12-21T23:00:00.000Z#" + id));
        return item;
    }

    private static void allWritesSucceed(DynamoDbClient client) {
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
    }

    @Test
    void anOldRecordInAnotherShardIsNotStarvedByAFrontShardWithFreshWork() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        AtomicInteger fresh = new AtomicInteger();
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> {
            QueryRequest request = invocation.getArgument(0);
            String shard = request.expressionAttributeValues().get(":gp").s();
            if (shard.equals("DUE#0")) {
                // 앞 샤드에는 새 건이 끊임없이 있다.
                String id = "FRESH-" + fresh.incrementAndGet();
                return QueryResponse.builder().items(List.of(item(id, "{}", "DUE#0"))).build();
            }
            return QueryResponse.builder().items(List.of(item("OLD-ONE", "{}", "DUE#1"))).build();
        });
        allWritesSucceed(client);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 2, POLICY, noopObserver(),
                DynamoOutboxAdapter.DEFAULT_MAX_PAGES_PER_CLAIM, 0);

        List<String> claimed = new ArrayList<>();
        for (int call = 0; call < 4; call++) {
            for (ClaimedEvent c : adapter.claimDue(NOW, 1, "relay-1")) {
                claimed.add(c.eventId());
            }
        }

        assertThat(claimed).as("old record in shard 1 is served while shard 0 has fresh work")
                .contains("OLD-ONE");
    }

    @Test
    void brokenItemsDoNotHideGoodItemsOnTheNextPage() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> lastKey = Map.of("pk", s("OUTBOX#BROKEN-2"), "sk", s("META"),
                "gsi_pk", s("DUE#0"), "gsi_sk", s("2026-12-21T23:00:00.000Z#BROKEN-2"));
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> {
            QueryRequest request = invocation.getArgument(0);
            if (request.hasExclusiveStartKey()) {
                return QueryResponse.builder().items(List.of(item("GOOD", "{}", "DUE#0"))).build();
            }
            // 첫 페이지는 limit(2)개가 모두 깨진 항목이다.
            return QueryResponse.builder()
                    .items(List.of(item("BROKEN-1", null, "DUE#0"), item("BROKEN-2", null, "DUE#0")))
                    .lastEvaluatedKey(lastKey)
                    .build();
        });
        allWritesSucceed(client);
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 2, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("GOOD");
        assertThat(observer.skipped).containsExactly("OUTBOX#BROKEN-1", "OUTBOX#BROKEN-2");
    }

    @Test
    void anObserverThatThrowsDoesNotChangeTheClaimResult() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(item("BROKEN", null, "DUE#0"), item("GOOD", "{}", "DUE#0"))).build());
        allWritesSucceed(client);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new DynamoOutboxAdapter.OutboxObserver() {
                    @Override
                    public void itemSkipped(String key, RuntimeException cause) {
                        throw new IllegalStateException("observer broke");
                    }

                    @Override
                    public void quarantineFailed(String key, RuntimeException cause) {
                    }

                    @Override
                    public void pageLimitReached(int pagesRead, int claimedSoFar) {
                    }

                    @Override
                    public void claimStopped(RuntimeException cause, int claimedSoFar) {
                        throw new IllegalStateException("observer broke again");
                    }
                });

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("GOOD");
    }

    @Test
    void deadPagingFollowsTheLastEvaluatedKeyEvenWhenAPageIsShort() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> cursorKey = Map.of("pk", s("OUTBOX#DEAD-1"), "sk", s("META"),
                "gsi_pk", s("DEAD"), "gsi_sk", s("2026-12-22T00:00:00.000Z#DEAD-1"));
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> {
            QueryRequest request = invocation.getArgument(0);
            if (request.expressionAttributeValues().containsKey(":cursor")) {
                return QueryResponse.builder().items(List.of(item("DEAD-2", "{}", "DEAD"))).build();
            }
            // 개수는 limit(5)보다 적지만 1MB 절단으로 뒤가 남은 응답이다.
            return QueryResponse.builder().items(List.of(item("DEAD-1", "{}", "DEAD"))).lastEvaluatedKey(cursorKey).build();
        });
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, noopObserver());

        com.ranikunlabs.platform.foundation.outbox.DeadPage first = adapter.listDead(null, 5);
        assertThat(first.records()).hasSize(1);
        assertThat(first.nextCursor()).isEqualTo("2026-12-22T00:00:00.000Z#DEAD-1");
        com.ranikunlabs.platform.foundation.outbox.DeadPage second = adapter.listDead(first.nextCursor(), 5);
        assertThat(second.records()).hasSize(1);
        assertThat(second.nextCursor()).isNull();
    }

    private static DynamoOutboxAdapter.OutboxObserver noopObserver() {
        return new DynamoOutboxAdapter.OutboxObserver() {
            @Override
            public void itemSkipped(String key, RuntimeException cause) {
            }

            @Override
            public void quarantineFailed(String key, RuntimeException cause) {
            }

            @Override
            public void pageLimitReached(int pagesRead, int claimedSoFar) {
            }

            @Override
            public void claimStopped(RuntimeException cause, int claimedSoFar) {
            }
        };
    }

    private static final class RecordingObserver implements DynamoOutboxAdapter.OutboxObserver {
        final List<String> skipped = new ArrayList<>();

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
        }
    }
}
