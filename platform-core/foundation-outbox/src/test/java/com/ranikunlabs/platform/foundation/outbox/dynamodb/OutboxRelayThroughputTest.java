package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayRunner;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 릴레이 처리량·상한 시험. Docker 없이 돈다. 가짜 색인은 샤드별 DUE#n 색인을 흉내 낸다.
 *
 * <p>임대 불가 항목은 알 수 없는 상태값({@code FUTURE_STATUS})으로 만든다. 이 값은 격리되지 않고 색인에 남으며,
 * 매 claim마다 다시 읽힌다. 실제 "앞쪽에 막힌 항목"과 같은 모양이다.
 */
class OutboxRelayThroughputTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
    private static final String BLOCKED_STATUS = "FUTURE_STATUS";

    /** 샤드별 DUE#n 색인을 흉내 낸다. 조건식은 평가하지 않는다(조건의 실제 차단은 DynamoDB 계약 시험의 몫). */
    private static final class FakeIndex {
        final List<Map<String, AttributeValue>> items = new ArrayList<>();
        int queries;

        synchronized QueryResponse query(QueryRequest request) {
            queries++;
            String shard = request.expressionAttributeValues().get(":gp").s();
            String bound = request.expressionAttributeValues().get(":bound").s();
            List<Map<String, AttributeValue>> matching = new ArrayList<>();
            for (Map<String, AttributeValue> item : items) {
                if (item.containsKey("gsi_pk") && item.get("gsi_pk").s().equals(shard)
                        && item.get("gsi_sk").s().compareTo(bound) <= 0) {
                    matching.add(item);
                }
            }
            matching.sort(Comparator.comparing(item -> item.get("gsi_sk").s()));
            if (request.hasExclusiveStartKey()) {
                String after = request.exclusiveStartKey().get("gsi_sk").s();
                // 실제 엔진은 색인 조건 밖의 시작 키를 거부한다. 그 경우를 흉내 낸다.
                if (after.compareTo(bound) > 0) {
                    throw new IllegalArgumentException("ExclusiveStartKey is outside the key condition");
                }
                matching.removeIf(item -> item.get("gsi_sk").s().compareTo(after) <= 0);
            }
            int limit = request.limit();
            int size = Math.min(limit, matching.size());
            List<Map<String, AttributeValue>> page = new ArrayList<>();
            for (Map<String, AttributeValue> item : matching.subList(0, size)) {
                page.add(new HashMap<>(item));
            }
            QueryResponse.Builder response = QueryResponse.builder().items(page);
            if (matching.size() > limit) {
                Map<String, AttributeValue> last = matching.get(size - 1);
                response.lastEvaluatedKey(Map.of(
                        "pk", last.get("pk"), "sk", last.get("sk"),
                        "gsi_pk", last.get("gsi_pk"), "gsi_sk", last.get("gsi_sk")));
            }
            return response.build();
        }

        synchronized GetItemResponse getItem(GetItemRequest request) {
            AttributeValue pk = request.key().get("pk");
            for (Map<String, AttributeValue> item : items) {
                if (item.get("pk").equals(pk)) {
                    return GetItemResponse.builder().item(new HashMap<>(item)).build();
                }
            }
            return GetItemResponse.builder().build();
        }

        /**
         * 조건부 갱신을 흉내 낸다. 어댑터가 쓰는 조건(AND로 이은 {@code #a = :v}, attribute_exists/not_exists)만 평가한다.
         * 하나라도 거짓이면 아무것도 쓰지 않고 조건 실패를 던진다. 동시 호출의 임대 경합을 CAS처럼 재현하려고 둔다.
         */
        synchronized void apply(TransactWriteItemsRequest request) {
            List<CancellationReason> reasons = new ArrayList<>();
            boolean failed = false;
            for (TransactWriteItem write : request.transactItems()) {
                Update update = write.update();
                if (update == null || update.conditionExpression() == null) {
                    reasons.add(CancellationReason.builder().code("None").build());
                    continue;
                }
                Map<String, AttributeValue> target = targetOf(update.key());
                boolean holds = holds(update.conditionExpression(), update.expressionAttributeNames(),
                        update.expressionAttributeValues(), target);
                failed |= !holds;
                reasons.add(CancellationReason.builder().code(holds ? "None" : "ConditionalCheckFailed").build());
            }
            if (failed) {
                throw TransactionCanceledException.builder().message("canceled").cancellationReasons(reasons).build();
            }
            applyWrites(request);
        }

        private Map<String, AttributeValue> targetOf(Map<String, AttributeValue> key) {
            for (Map<String, AttributeValue> item : items) {
                if (item.get("pk").equals(key.get("pk"))) {
                    return item;
                }
            }
            return null;
        }

        private static boolean holds(String condition, Map<String, String> names, Map<String, AttributeValue> values,
                                     Map<String, AttributeValue> item) {
            for (String clause : condition.split(" AND ")) {
                String c = clause.trim();
                if (c.startsWith("attribute_exists(") || c.startsWith("attribute_not_exists(")) {
                    boolean want = c.startsWith("attribute_exists(");
                    String name = names.get(c.substring(c.indexOf('(') + 1, c.length() - 1).trim());
                    boolean exists = item != null && item.containsKey(name);
                    if (exists != want) {
                        return false;
                    }
                } else {
                    String[] parts = c.split(" = ");
                    if (parts.length != 2) {
                        throw new IllegalStateException("unsupported condition: " + c);
                    }
                    AttributeValue expected = values.get(parts[1].trim());
                    AttributeValue actual = item == null ? null : item.get(names.get(parts[0].trim()));
                    if (expected == null || !expected.equals(actual)) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** SET와 REMOVE 갱신만 적용한다. 조건은 apply가 이미 확인했다. */
        private void applyWrites(TransactWriteItemsRequest request) {
            // 인터럽트 상태에서는 저장소 쓰기가 실패한다고 가정한다(실제 SDK 호출도 인터럽트에 민감하다).
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("write attempted while interrupted");
            }
            for (TransactWriteItem write : request.transactItems()) {
                Update update = write.update();
                if (update == null) {
                    continue;
                }
                String expression = update.updateExpression();
                String set = expression;
                String remove = null;
                int at = expression.indexOf(" REMOVE ");
                if (at >= 0) {
                    set = expression.substring(0, at);
                    remove = expression.substring(at + " REMOVE ".length());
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
                for (String assignment : set.substring("SET ".length()).split(", ")) {
                    String[] parts = assignment.split(" = ");
                    target.put(update.expressionAttributeNames().get(parts[0]),
                            update.expressionAttributeValues().get(parts[1]));
                }
                if (remove != null) {
                    for (String name : remove.split(", ")) {
                        target.remove(update.expressionAttributeNames().get(name.trim()));
                    }
                }
            }
        }

        Map<String, AttributeValue> byId(String id) {
            for (Map<String, AttributeValue> item : items) {
                if (item.get("pk").s().equals("OUTBOX#" + id)) {
                    return item;
                }
            }
            throw new IllegalStateException("no item " + id);
        }

        long countStatus(String status) {
            return items.stream().filter(item -> item.get("status").s().equals(status)).count();
        }
    }

    private static DynamoDbClient clientOver(FakeIndex index) {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> index.query(invocation.getArgument(0)));
        when(client.getItem(any(GetItemRequest.class))).thenAnswer(invocation -> index.getItem(invocation.getArgument(0)));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class))).thenAnswer(invocation -> {
            index.apply(invocation.getArgument(0));
            return TransactWriteItemsResponse.builder().build();
        });
        return client;
    }

    /** 색인 항목 하나. due 순서는 seq로 정해 샤드 안에서 seq가 작을수록 앞에 온다. */
    private static Map<String, AttributeValue> item(String id, int shard, int seq, String status) {
        String due = String.format("2026-12-21T22:%02d:%02d.000Z", seq / 60, seq % 60);
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s("OUTBOX#" + id));
        item.put("sk", s("META"));
        item.put("event_id", s(id));
        item.put("event_type", s("notification.requested"));
        item.put("partition_key", s("account-1"));
        item.put("payload", s("{}"));
        item.put("created_at", s("2026-12-21T22:00:00.000Z"));
        item.put("status", s(status));
        item.put("attempt", n(0));
        item.put("fence", n(0));
        item.put("due_at", s(due));
        item.put("gsi_pk", s("DUE#" + shard));
        item.put("gsi_sk", s(due + "#" + id));
        return item;
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    private static final class NoopObserver implements DynamoOutboxAdapter.OutboxObserver {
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
    }

    /** 샤드 4개. 앞쪽 {@code frontShards}개 샤드에는 임대 불가 항목을 {@code blockedPerFrontShard}개씩 둔다. 정상 건은 샤드당 50건. */
    private static FakeIndex shardedIndex(int frontShards, int blockedPerFrontShard) {
        FakeIndex index = new FakeIndex();
        int seq = 1;
        for (int shard = 0; shard < 4; shard++) {
            int blocked = shard < frontShards ? blockedPerFrontShard : 0;
            for (int i = 0; i < blocked; i++) {
                index.items.add(item("B" + shard + "-" + i, shard, seq++, BLOCKED_STATUS));
            }
            for (int i = 0; i < 50; i++) {
                index.items.add(item("N" + shard + "-" + i, shard, seq++, "PENDING"));
            }
        }
        return index;
    }

    /** 실행기를 limit 50으로 네 번 돌려 정상 200건이 정확히 한 번씩 발행되는지 본다. */
    private static void assertFourRunsPublishEveryNormalOnce(int frontShards, int blockedPerFrontShard) {
        FakeIndex index = shardedIndex(frontShards, blockedPerFrontShard);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, publisher, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        for (int run = 1; run <= 4; run++) {
            OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");
            assertThat(summary.claimed()).as("run %d claimed", run).isEqualTo(50);
            assertThat(summary.published()).as("run %d published", run).isEqualTo(50);
        }

        assertThat(published).hasSize(200);
        assertThat(published).doesNotHaveDuplicates();
        assertThat(published).allMatch(id -> id.startsWith("N"));
        assertThat(index.countStatus("DEAD")).isZero();
    }

    /**
     * 앞쪽 {@code blockedShards}개 샤드는 임대 불가 항목으로 막고, 나머지 샤드에만 정상 건을 둔다.
     * 막히지 않은 샤드의 정상 건이 상한 때문에 밀려나는지 본다.
     */
    private static FakeIndex blockedAndCleanShards(int blockedShards, int blockedPerShard, int normalPerCleanShard) {
        FakeIndex index = new FakeIndex();
        int seq = 1;
        for (int shard = 0; shard < 4; shard++) {
            if (shard < blockedShards) {
                for (int i = 0; i < blockedPerShard; i++) {
                    index.items.add(item("B" + shard + "-" + i, shard, seq++, BLOCKED_STATUS));
                }
            } else {
                for (int i = 0; i < normalPerCleanShard; i++) {
                    index.items.add(item("N" + shard + "-" + i, shard, seq++, "PENDING"));
                }
            }
        }
        return index;
    }

    /** 막히지 않은 샤드의 정상 건이 실행마다 limit(50)만큼 정확히 한 번씩 나가는지 본다. */
    private static void assertCleanShardsFlowEveryRun(int blockedShards, int blockedPerShard) {
        int cleanShards = 4 - blockedShards;
        int normalPerCleanShard = 100;
        FakeIndex index = blockedAndCleanShards(blockedShards, blockedPerShard, normalPerCleanShard);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, publisher, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        int runs = cleanShards * normalPerCleanShard / 50;
        for (int run = 1; run <= runs; run++) {
            OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");
            assertThat(summary.claimed()).as("run %d claimed", run).isEqualTo(50);
            assertThat(summary.published()).as("run %d published", run).isEqualTo(50);
        }

        assertThat(published).hasSize(cleanShards * normalPerCleanShard);
        assertThat(published).doesNotHaveDuplicates();
        assertThat(published).allMatch(id -> id.startsWith("N"));
        assertThat(index.countStatus("DEAD")).isZero();
    }

    @Test
    void oneShardWith250BlockedItemsDoesNotStarveTheOtherShards() {
        assertCleanShardsFlowEveryRun(1, 250);
    }

    @Test
    void oneShardWith300BlockedItemsDoesNotStarveTheOtherShards() {
        assertCleanShardsFlowEveryRun(1, 300);
    }

    @Test
    void threeShardsWith84BlockedItemsEachDoNotStarveTheCleanShard() {
        assertCleanShardsFlowEveryRun(3, 84);
    }

    @Test
    void threeShardsWith250BlockedItemsEachDoNotStarveTheCleanShard() {
        assertCleanShardsFlowEveryRun(3, 250);
    }

    /**
     * 모든 샤드(4개)에 임대 불가 항목을 {@code blockedPerShard}개씩 두고 샤드마다 정상 50건을 뒤에 둔다.
     * limit 50으로 돌려 정상 200건이 유한 실행 안에 정확히 한 번씩 나가는지 본다. 실행마다 조회는 상한 이하여야 한다.
     */
    private static void assertAllShardsBlockedDrainInFiniteRuns(int blockedPerShard) {
        final int maxRuns = 20;
        FakeIndex index = shardedIndex(4, blockedPerShard);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, publisher, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        // 러너는 claimDue를 limit 1로 여러 번 부르므로 실행 단위 조회 수는 상한이 아니다. 호출당 상한은 별도 시험이 본다.
        int runs = 0;
        while (published.size() < 200 && runs < maxRuns) {
            runs++;
            OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");
            assertThat(summary.claimed()).as("run %d claimed", runs).isLessThanOrEqualTo(50);
        }

        assertThat(published).as("normal events published within %d runs", maxRuns).hasSize(200);
        assertThat(published).doesNotHaveDuplicates();
        assertThat(published).allMatch(id -> id.startsWith("N"));
        assertThat(index.countStatus("DEAD")).isZero();
    }

    @Test
    void allShardsWith75BlockedItemsStillDrainEveryNormalEventInFiniteRuns() {
        assertAllShardsBlockedDrainInFiniteRuns(75);
    }

    @Test
    void allShardsWith84BlockedItemsStillDrainEveryNormalEventInFiniteRuns() {
        assertAllShardsBlockedDrainInFiniteRuns(84);
    }

    @Test
    void allShardsWith249BlockedItemsStillDrainEveryNormalEventInFiniteRuns() {
        assertAllShardsBlockedDrainInFiniteRuns(249);
    }

    @Test
    void allShardsWith300BlockedItemsStillDrainEveryNormalEventInFiniteRuns() {
        assertAllShardsBlockedDrainInFiniteRuns(300);
    }

    /** 막힌 항목이 깊어도 샤드 첫 페이지는 매 호출 읽는다. 앞쪽에 새로 온 정상 건은 그 실행에서 바로 나간다. */
    @Test
    void aNewNormalEventAtTheFrontOfABlockedShardIsClaimedInTheSameRun() {
        FakeIndex index = blockedAndCleanShards(1, 300, 0);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, publisher, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        for (int run = 1; run <= 10; run++) {
            // 막힌 항목보다 앞선 due를 가진 새 건(seq 0 자리)을 샤드 0 맨 앞에 넣는다.
            index.items.add(item("F" + run, 0, 0, "PENDING"));
            runner.runOnce(5, "relay-1");
            assertThat(published).as("run %d publishes the new front item", run).contains("F" + run);
        }
    }

    /** 막히지 않은 샤드에 실행마다 9건씩 새로 들어와도, 실행마다 9건씩 밀리지 않고 나간다. 막힌 샤드는 250건이다. */
    @Test
    void nineNewEventsPerRunKeepFlowingBesideA250BlockedShard() {
        FakeIndex index = blockedAndCleanShards(1, 250, 0);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, publisher, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        for (int run = 1; run <= 10; run++) {
            for (int i = 0; i < 9; i++) {
                index.items.add(item("L" + run + "-" + i, 1, 1000 + run * 10 + i, "PENDING"));
            }
            OutboxRelayRunner.RunSummary summary = runner.runOnce(9, "relay-1");
            assertThat(summary.claimed()).as("run %d claimed", run).isEqualTo(9);
            assertThat(summary.published()).as("run %d published", run).isEqualTo(9);
        }
        assertThat(published).hasSize(90).doesNotHaveDuplicates();
    }

    /** 같은 어댑터를 여러 스레드가 동시에 불러도 한 건이 두 번 임대되지 않는다. 재개 위치는 스레드 안전해야 한다. */
    @Test
    void concurrentClaimsOnOneAdapterNeverLeaseTheSameEventTwice() throws Exception {
        FakeIndex index = shardedIndex(4, 80);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<List<ClaimedEvent>>> futures = new ArrayList<>();
            for (int call = 0; call < 40; call++) {
                futures.add(pool.submit(() -> adapter.claimDue(NOW, 5, "relay-" + Thread.currentThread().getId())));
            }
            List<String> claimedIds = new ArrayList<>();
            for (Future<List<ClaimedEvent>> future : futures) {
                for (ClaimedEvent event : future.get()) {
                    claimedIds.add(event.eventId());
                }
            }
            assertThat(claimedIds).doesNotHaveDuplicates();
            assertThat(claimedIds).isNotEmpty().allMatch(id -> id.startsWith("N"));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 실행마다 새 어댑터를 만든다(Lambda 콜드 스타트 모델). 재개 위치는 실행 사이에 남지 않으므로 한 실행 안에서 끝까지 가야 한다.
     */
    private static void assertFreshAdapterEachRunDrains(FakeIndex index, int runsCap, int expectedPublished) {
        List<String> published = new ArrayList<>();
        OutboxPublisher publisher = event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        int runs = 0;
        while (published.size() < expectedPublished && runs < runsCap) {
            runs++;
            DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                    new NoopObserver());
            new OutboxRelayRunner(adapter, publisher, () -> NOW, Duration.ofSeconds(20), Duration.ofSeconds(5))
                    .runOnce(50, "relay-1");
        }
        assertThat(published).as("published within %d fresh-adapter runs", runsCap).hasSize(expectedPublished);
        assertThat(published).doesNotHaveDuplicates();
        assertThat(published).allMatch(id -> id.startsWith("N"));
    }

    @Test
    void freshAdapterEachRunDrainsAllShardsWith75BlockedItems() {
        assertFreshAdapterEachRunDrains(shardedIndex(4, 75), 20, 200);
    }

    @Test
    void freshAdapterEachRunDrainsAllShardsWith249BlockedItems() {
        assertFreshAdapterEachRunDrains(shardedIndex(4, 249), 20, 200);
    }

    @Test
    void freshAdapterEachRunDrainsAllShardsWith300BlockedItems() {
        assertFreshAdapterEachRunDrains(shardedIndex(4, 300), 20, 200);
    }

    @Test
    void freshAdapterEachRunDrainsOneShardWith200BlockedItems() {
        assertFreshAdapterEachRunDrains(blockedAndCleanShards(1, 200, 50), 20, 150);
    }

    /** 빈 큐는 샤드마다 한 번씩만 읽고 끝난다(조회 4). */
    @Test
    void anEmptyQueueCostsOneQueryPerShardAndOneCallPerRun() {
        FakeIndex index = new FakeIndex();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, event -> new OutboxPublisher.Published(), () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");

        assertThat(index.queries).isEqualTo(4);
        assertThat(summary.emptyClaimLimitReached()).isFalse();
        assertThat(summary.stalled()).isFalse();
    }

    /** 샤드 9개, 기본 상한 10(이어 읽기 예산은 호출당 1페이지). 샤드마다 막힌 항목 뒤에 정상 1건을 둔다. */
    private static FakeIndex nineShards(int blockedPerShard) {
        FakeIndex index = new FakeIndex();
        int seq = 1;
        for (int shard = 0; shard < 9; shard++) {
            for (int i = 0; i < blockedPerShard; i++) {
                index.items.add(item("B" + shard + "-" + i, shard, seq++, BLOCKED_STATUS));
            }
            index.items.add(item("N" + shard, shard, seq++, "PENDING"));
        }
        return index;
    }

    private static OutboxRelayRunner nineShardRunner(FakeIndex index) {
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 9, POLICY,
                new NoopObserver());
        return new OutboxRelayRunner(adapter, event -> new OutboxPublisher.Published(), () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));
    }

    /** 실행마다 새 어댑터를 만들면 같은 앞부분만 다시 읽어 정상 건에 영영 닿지 못한다. 매 실행이 그 상태를 알려야 한다. */
    @Test
    void everyFreshAdapterRunReportsTheStallWhenTheBlockIsDeeperThanOneRunCanRead() {
        FakeIndex index = nineShards(240);

        for (int run = 1; run <= 3; run++) {
            OutboxRelayRunner.RunSummary summary = nineShardRunner(index).runOnce(50, "relay-1");
            assertThat(summary.claimed()).as("run %d claimed", run).isZero();
            assertThat(summary.stalled()).as("run %d stalled", run).isTrue();
        }
        assertThat(index.countStatus("PENDING")).isEqualTo(9);
    }

    /** 어댑터를 유지하면 다음 실행이 이어 읽어 정상 건을 내보내고 멈춤 신호가 사라진다. */
    @Test
    void aKeptAdapterLeavesTheStallOnTheNextRun() {
        OutboxRelayRunner runner = nineShardRunner(nineShards(240));

        assertThat(runner.runOnce(50, "relay-1").stalled()).isTrue();
        OutboxRelayRunner.RunSummary second = runner.runOnce(50, "relay-1");

        assertThat(second.published()).isPositive();
        assertThat(second.stalled()).isFalse();
    }

    /** README의 단발 실행 깊이 식: 25 × (1 + ⌊64 × (10 − 9) / 9⌋) = 200건 안쪽의 정상 건은 새 어댑터 한 실행에서도 전부 나간다. */
    @Test
    void aFreshAdapterRunReachesEventsWithinTheDocumentedDepth() {
        OutboxRelayRunner.RunSummary summary = nineShardRunner(nineShards(199)).runOnce(50, "relay-1");

        assertThat(summary.published()).isEqualTo(9);
        assertThat(summary.stalled()).isFalse();
    }

    /**
     * 정상 200건 큐를 한 실행으로 비우는 조회 수는 dev 기준 어댑터와 같다(이 하네스에서 둘 다 200, 측정값).
     * 임대 수에 닿으면 끝나므로 마지막 빈 호출이 없다. 검수 표의 204는 다른 하네스(마지막 빈 호출 포함) 값이다.
     */
    @Test
    void aHealthyQueueKeepsTheQueryCountOfTheBaseline() {
        FakeIndex index = shardedIndex(0, 0);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, event -> {
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        }, () -> NOW, Duration.ofSeconds(20), Duration.ofSeconds(5));

        runner.runOnce(200, "relay-1");

        assertThat(published).hasSize(200);
        assertThat(index.queries).isEqualTo(200);
    }

    /** 전부 막혔어도 실행은 호출 상한(64회) 안에서 끝난다. 조회는 호출 수 × 페이지 상한을 넘지 않는다. */
    @Test
    void aRunEndsWithinItsCallBudgetWhenEverythingIsBlocked() {
        FakeIndex index = shardedIndex(4, 5000);
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, event -> new OutboxPublisher.Published(), () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");

        assertThat(summary.stalled()).as("a blocked queue is not an empty queue").isTrue();
        assertThat(summary.deadlineReached()).isFalse();
        // 반복 상한 = 임대 수(50) + 빈 상한 호출 수(64). 호출당 조회는 페이지 상한 이하다.
        assertThat(index.queries).isLessThanOrEqualTo((50 + OutboxRelayRunner.MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN)
                * DynamoOutboxAdapter.DEFAULT_MAX_PAGES_PER_CLAIM);
    }

    /**
     * 저장한 재개 위치가 이번 호출의 시각 상한보다 뒤이면 버린다. 실제 엔진은 그런 시작 키를 거부한다.
     * 첫 호출은 22:03 근처까지 재개 위치를 남기고, 둘째 호출은 22:00:30 시각 상한으로 읽는다.
     */
    @Test
    void aResumePositionBeyondTheNewBoundIsDroppedNotSentToTheEngine() {
        FakeIndex index = new FakeIndex();
        // 시각 상한 22:00:30 안에 막힌 항목 30개(첫 페이지 25건을 넘어 2단계에 닿게 한다)와 깊은 막힘을 둔다.
        for (int seq = 1; seq <= 30; seq++) {
            index.items.add(item("B-" + seq, 0, seq, BLOCKED_STATUS));
        }
        for (int seq = 60; seq < 240; seq++) {
            index.items.add(item("B-" + seq, 0, seq, BLOCKED_STATUS));
        }
        List<String> stops = new ArrayList<>();
        DynamoOutboxAdapter.OutboxObserver recording = new DynamoOutboxAdapter.OutboxObserver() {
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
                stops.add(cause.getMessage());
            }
        };
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY, recording);

        // 첫 호출(시각 상한 끝)은 깊은 곳까지 재개 위치를 남긴다.
        adapter.claimDue(NOW, 1, "relay-1");
        // 샤드 맨 앞에 정상 건이 새로 온다. 둘째 호출(시각 상한 22:00:30)은 저장된 재개 위치를 버리고 이 건을 집어야 한다.
        index.items.add(item("N-EARLY", 0, 0, "PENDING"));
        List<ClaimedEvent> second = adapter.claimDue(Instant.parse("2026-12-21T22:00:30.000Z"), 2, "relay-1");

        assertThat(second).extracting(ClaimedEvent::eventId).containsExactly("N-EARLY");
        // 저장소가 시작 키를 거부하면 claim은 이미 임대한 건을 살리고 중단을 알린다. 그 알림이 없어야 정상이다.
        assertThat(stops).as("claim must not stop on a rejected start key").isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    /** 발행 실패 기록의 시각은 현재 시각과 기한 중 늦은 쪽이다. 기한 전에 실패해도 기한 + 대기로 잡혀야 한다. */
    @Test
    void aFailureBeforeTheDeadlineIsStampedAtTheDeadline() {
        FakeIndex index = new FakeIndex();
        index.items.add(item("E1", 0, 1, "PENDING"));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxPublisher fast = event -> new OutboxPublisher.RetryableFailure("fast");
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, fast, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        runner.runOnce(1, "relay-1");

        Instant nextAt = Instant.parse(index.byId("E1").get("due_at").s());
        assertThat(nextAt).isAfterOrEqualTo(NOW.plusSeconds(30));
    }

    /** 인터럽트 상태는 실패 기록이 끝난 뒤에 복원한다. 기록 전에 복원하면 쓰기가 막혀 기록이 실패한다. */
    @Test
    void interruptIsRestoredOnlyAfterTheFailureIsRecorded() {
        FakeIndex index = new FakeIndex();
        index.items.add(item("I1", 0, 1, "PENDING"));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxPublisher interrupted = event -> {
            sneakyThrow(new InterruptedException("stop"));
            return null;
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, interrupted, () -> NOW,
                Duration.ofSeconds(20), Duration.ofSeconds(5));
        try {
            OutboxRelayRunner.RunSummary summary = runner.runOnce(1, "relay-1");

            assertThat(summary.failureRecordFailed()).isZero();
            assertThat(index.byId("I1").get("status").s()).isEqualTo("RETRY_WAIT");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    /** Error 경로도 실패 시각을 현재와 기한 중 늦은 쪽으로 잡는다. 발행이 기한을 넘겼으면 현재 시각이 기준이다. */
    @Test
    void theErrorPathUsesTheSameFailureTimeAfterAnOverrun() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        FakeIndex index = new FakeIndex();
        index.items.add(item("R1", 0, 1, "PENDING"));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxPublisher overrunThenError = event -> {
            clock.updateAndGet(now -> now.plusSeconds(25));
            throw new AssertionError("boom");
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, overrunThenError, clock::get,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        assertThatThrownBy(() -> runner.runOnce(1, "relay-1")).isInstanceOf(AssertionError.class);

        Instant nextAt = Instant.parse(index.byId("R1").get("due_at").s());
        assertThat(nextAt).isAfterOrEqualTo(NOW.plusSeconds(35));
    }

    @Test
    void nineBlockedItemsInFrontOfOneShardDoNotStopTheRuns() {
        assertFourRunsPublishEveryNormalOnce(1, 9);
    }

    @Test
    void tenBlockedItemsInFrontOfOneShardDoNotStopTheRuns() {
        assertFourRunsPublishEveryNormalOnce(1, 10);
    }

    @Test
    void elevenBlockedItemsInFrontOfOneShardDoNotStopTheRuns() {
        assertFourRunsPublishEveryNormalOnce(1, 11);
    }

    @Test
    void thirtyBlockedItemsInFrontOfOneShardDoNotStopTheRuns() {
        assertFourRunsPublishEveryNormalOnce(1, 30);
    }

    @Test
    void thirtyBlockedItemsInFrontOfEveryShardStillPublishEveryNormalOnce() {
        assertFourRunsPublishEveryNormalOnce(4, 30);
    }

    @Test
    void slowPublisherWithRetriesNeverMovesUnpublishedItemsToDead() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        FakeIndex index = new FakeIndex();
        for (int i = 1; i <= 50; i++) {
            index.items.add(item("S" + i, 0, i, "PENDING"));
        }
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        List<String> published = new ArrayList<>();
        OutboxPublisher slow = event -> {
            clock.updateAndGet(now -> now.plusSeconds(5));
            published.add(event.eventId());
            return new OutboxPublisher.Published();
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, slow, clock::get,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        for (int run = 1; run <= 3; run++) {
            runner.runOnce(50, "relay-1");
        }

        assertThat(index.countStatus("DEAD")).isZero();
        assertThat(published).hasSize(12).doesNotHaveDuplicates();
        assertThat(index.countStatus("PUBLISHED")).isEqualTo(12);
        assertThat(index.countStatus("PENDING")).isEqualTo(38);
    }

    @Test
    void oneClaimReadsAtMostTheCapEvenWhenEveryShardIsBlocked() {
        FakeIndex index = new FakeIndex();
        int seq = 1;
        for (int shard = 0; shard < 4; shard++) {
            for (int i = 0; i < 300; i++) {
                index.items.add(item("B" + shard + "-" + i, shard, seq++, BLOCKED_STATUS));
            }
        }
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());

        List<?> claimed = adapter.claimDue(NOW, 5, "relay-1");

        assertThat(claimed).isEmpty();
        assertThat(index.queries).isEqualTo(DynamoOutboxAdapter.DEFAULT_MAX_PAGES_PER_CLAIM);
    }

    @Test
    void retryWaitAfterAnOverrunPublishIsMeasuredFromTheDeadlineOrLaterNotFromTheStartOfTheCall() {
        AtomicReference<Instant> clock = new AtomicReference<>(NOW);
        FakeIndex index = new FakeIndex();
        index.items.add(item("E1", 0, 1, "PENDING"));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 4, POLICY,
                new NoopObserver());
        OutboxPublisher overrun = event -> {
            clock.updateAndGet(now -> now.plusSeconds(25));
            return new OutboxPublisher.RetryableFailure("slow");
        };
        OutboxRelayRunner runner = new OutboxRelayRunner(adapter, overrun, clock::get,
                Duration.ofSeconds(20), Duration.ofSeconds(5));

        runner.runOnce(5, "relay-1");

        Map<String, AttributeValue> stored = index.byId("E1");
        assertThat(stored.get("status").s()).isEqualTo("RETRY_WAIT");
        Instant nextAt = Instant.parse(stored.get("due_at").s());
        // 실패 시각 = max(현재 NOW+25s, 기한 NOW+20s) = NOW+25s. 다음 시도 = 실패 시각 + 정책 대기 10s.
        assertThat(nextAt).isAfterOrEqualTo(NOW.plusSeconds(35));
    }
}
