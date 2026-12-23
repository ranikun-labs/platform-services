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
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Docker 없이 도는 claim 상한·격리 시험. DynamoDB 전용이다.
 *
 * <p>인메모리 어댑터는 페이지도 깨진 항목도 만들지 않으므로 TCK에 올리지 않는다. 가짜 색인({@link FakeIndex})은
 * claim이 쓰는 SET 갱신, 페이지 커서, 일관된 읽기를 흉내 낸다. 조건식은 시험이 요청 본문에서 따로 확인한다.
 * 가짜 색인은 조건을 평가하지 않는다. 조건이 실제로 막는지는 DynamoDB 계약 시험(Docker 필요)의 몫이다.
 */
class DynamoOutboxClaimBoundTest {

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));

    // ---- 가짜 색인 ----------------------------------------------------------------------------

    /** 한 샤드(DUE#0)만 쓰는 최소 색인. 페이지는 복사본을 돌려준다(실제 응답처럼 스냅샷). */
    private static final class FakeIndex {
        final List<Map<String, AttributeValue>> items = new ArrayList<>();
        final List<String> updates = new ArrayList<>();
        /** true면 색인 투영에서 payload가 빠진다(보조 색인 투영 범위 문제를 재현). */
        boolean projectionDropsPayload;
        /** 페이지를 만든 뒤, 응답을 돌려주기 전에 한 번 실행한다(읽기 직후 운영자 복구를 재현). */
        Runnable afterQuery = () -> {
        };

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
            int size = Math.min(limit, matching.size());
            List<Map<String, AttributeValue>> page = new ArrayList<>();
            for (Map<String, AttributeValue> item : matching.subList(0, size)) {
                Map<String, AttributeValue> copy = new HashMap<>(item);
                if (projectionDropsPayload) {
                    copy.remove("payload");
                }
                page.add(copy);
            }
            QueryResponse.Builder response = QueryResponse.builder().items(page);
            if (matching.size() > limit) {
                Map<String, AttributeValue> last = matching.get(size - 1);
                response.lastEvaluatedKey(Map.of(
                        "pk", last.get("pk"), "sk", last.get("sk"),
                        "gsi_pk", last.get("gsi_pk"), "gsi_sk", last.get("gsi_sk")));
            }
            afterQuery.run();
            return response.build();
        }

        /** 기본 테이블의 현재 값을 돌려준다(일관된 읽기). */
        GetItemResponse getItem(GetItemRequest request) {
            AttributeValue pk = request.key().get("pk");
            for (Map<String, AttributeValue> item : items) {
                if (item.get("pk").equals(pk)) {
                    return GetItemResponse.builder().item(new HashMap<>(item)).build();
                }
            }
            return GetItemResponse.builder().build();
        }

        /** SET 갱신만 적용한다. 조건은 평가하지 않는다. */
        void apply(TransactWriteItemsRequest request) {
            for (TransactWriteItem write : request.transactItems()) {
                Update update = write.update();
                if (update == null) {
                    continue;
                }
                updates.add(update.updateExpression());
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

        long quarantineUpdates() {
            return updates.stream().filter(e -> e.contains("#qgp")).count();
        }

        Map<String, AttributeValue> byId(String id) {
            for (Map<String, AttributeValue> item : items) {
                if (item.get("pk").s().equals("OUTBOX#" + id)) {
                    return item;
                }
            }
            throw new IllegalStateException("no item " + id);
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

    /** 정상 항목. due 순서는 index로 정해 gsi_sk가 입력 순서와 같게 한다. */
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
        when(client.getItem(any(GetItemRequest.class))).thenAnswer(invocation -> index.getItem(invocation.getArgument(0)));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class))).thenAnswer(invocation -> {
            index.apply(invocation.getArgument(0));
            return TransactWriteItemsResponse.builder().build();
        });
        return client;
    }

    // ---- 상한 ---------------------------------------------------------------------------------

    @Test
    void pageCapReturnsTheLeasesAlreadyTakenAndLeavesTheRestForTheNextCall() {
        // 페이지 크기는 max(limit, 25) = 25다. 1페이지: 정상 V1 + 깨진 24건. 2페이지: 깨진 25건. 상한 2페이지에서 끊는다.
        // 3페이지의 V2·V3는 첫 호출이 읽지 않는다. 이미 임대한 V1은 잃지 않는다.
        FakeIndex index = new FakeIndex();
        index.items.add(valid("V1", 1));
        for (int i = 1; i <= 49; i++) {
            index.items.add(broken("C" + i, i + 1));
        }
        index.items.add(valid("V2", 51));
        index.items.add(valid("V3", 52));
        RecordingObserver recording = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                recording, 2);

        List<ClaimedEvent> first = adapter.claimDue(NOW, 3, "relay-1");

        assertThat(first).extracting(ClaimedEvent::eventId).containsExactly("V1");
        assertThat(recording.limits).containsExactly("2/1");
        assertThat(recording.skipped).hasSize(49);

        List<ClaimedEvent> second = adapter.claimDue(NOW, 3, "relay-1");

        assertThat(second).extracting(ClaimedEvent::eventId).containsExactly("V2", "V3");
    }

    @Test
    void corruptItemsBeyondTheCapDoNotStarveTheHealthyItemBehindThem() {
        // 앞쪽 깨진 50건(페이지 25건 × 2)이 상한 2페이지를 모두 쓴다. 첫 호출은 비어 있다.
        // 격리된 항목은 색인에서 빠지므로 다음 호출이 뒤쪽 정상 건에 닿는다.
        FakeIndex index = new FakeIndex();
        for (int i = 1; i <= 50; i++) {
            index.items.add(broken("C" + i, i));
        }
        index.items.add(valid("V1", 51));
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

    @Test
    void aCapNotAboveTheShardCountIsRejectedAtConstruction() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        RecordingObserver observer = new RecordingObserver();

        assertThatThrownBy(() -> new DynamoOutboxAdapter(client, "t", "outbox-due", 4, POLICY, observer, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shardCount + 1");
        // 상한이 샤드 수와 같으면 재개 예산이 0이라 거부한다(경계). 한 페이지 위부터 허용한다.
        assertThatThrownBy(() -> new DynamoOutboxAdapter(client, "t", "outbox-due", 4, POLICY, observer, 4))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("resume");
        new DynamoOutboxAdapter(client, "t", "outbox-due", 4, POLICY, observer, 5);
    }

    @Test
    void theDefaultCapIsRejectedWhenTheShardCountReachesIt() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        RecordingObserver observer = new RecordingObserver();

        assertThatThrownBy(() -> new DynamoOutboxAdapter(client, "t", "outbox-due", 10, POLICY, observer))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shardCount + 1");
    }

    // ---- 격리: 재확인과 조건 ----------------------------------------------------------------

    @Test
    void theQuarantineWriteMovesOnlyTheIndexKeyAndGuardsOnTheRereadJudgement() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> broken = broken("C1", 1);
        broken.remove("due_at"); // 다시 읽을 때 due_at도 없다. 조건은 "없음"을 확인해야 한다.
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().items(List.of(broken)).build());
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(broken).build());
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
        // 자리 번호(#j3 등)가 아니라 속성 이름으로 단언한다. 색인 순서가 바뀌어도 의미가 같아야 한다.
        Map<String, String> names = update.expressionAttributeNames();
        Map<String, AttributeValue> values = update.expressionAttributeValues();
        String condition = update.conditionExpression();
        Set<String> absent = new HashSet<>();
        Set<String> exists = new HashSet<>();
        Matcher not = Pattern.compile("attribute_not_exists\\((#\\w+)\\)").matcher(condition);
        while (not.find()) {
            absent.add(names.get(not.group(1)));
        }
        Matcher ex = Pattern.compile("attribute_exists\\((#\\w+)\\)").matcher(condition);
        while (ex.find()) {
            exists.add(names.get(ex.group(1)));
        }
        Map<String, AttributeValue> equal = new HashMap<>();
        Matcher eq = Pattern.compile("(#\\w+) = (:\\w+)").matcher(condition);
        while (eq.find()) {
            equal.put(names.get(eq.group(1)), values.get(eq.group(2)));
        }
        assertThat(exists).containsExactly("pk");
        assertThat(absent).containsExactlyInAnyOrder("payload", "due_at", "published_at");
        assertThat(equal).containsEntry("status", s("PENDING"))
                .containsEntry("attempt", n(0))
                .containsEntry("fence", n(0))
                .containsEntry("gsi_pk", s("DUE#0"))
                .containsKey("gsi_sk");
        assertThat(equal).doesNotContainKey("payload");
        assertThat(update.updateExpression()).doesNotContain("REMOVE").doesNotContain("payload");
    }

    @Test
    void aFailedQuarantineWriteIsReportedAndTheClaimContinues() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("BROKEN", 1), valid("OK", 2))).build());
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder()
                .item(broken("BROKEN", 1)).build());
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
        // 다른 워커나 운영자가 먼저 바꿔 조건이 어긋났다. 쓰지 않고, 실패로도 세지 않는다. 다음 claim이 다시 판단한다.
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("BROKEN", 1), valid("OK", 2))).build());
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder()
                .item(broken("BROKEN", 1)).build());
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
    void aProjectionThatDropsThePayloadDoesNotQuarantineAHealthyRecord() {
        // 회귀(M1-A): 보조 색인 투영에 payload가 빠졌지만 기본 항목은 정상이다. 정상 건을 격리하면 유실이다.
        FakeIndex index = new FakeIndex();
        index.items.add(valid("V1", 1));
        index.projectionDropsPayload = true;
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("V1");
        assertThat(index.quarantineUpdates()).isZero();
        assertThat(observer.skipped).isEmpty();
    }

    @Test
    void aPayloadRestoredAfterTheIndexReadIsNotQuarantined() {
        // 회귀(M1-B): 색인을 읽은 직후 운영자가 payload를 복구했다. 일관된 재읽기가 복구본을 보므로 격리하지 않는다.
        FakeIndex index = new FakeIndex();
        index.items.add(broken("C1", 1));
        index.afterQuery = () -> {
            index.items.get(0).put("payload", s("{}"));
            index.afterQuery = () -> {
            };
        };
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("C1");
        assertThat(index.quarantineUpdates()).isZero();
    }

    @Test
    void aMissingDueAtIsQuarantinedInsteadOfCrashingTheClaimBehindIt() {
        // 회귀(M2): PENDING인데 due_at만 없다. 예전에는 try 밖 isClaimable에서 NPE가 났고, 뒤 샤드가 굶었다.
        FakeIndex index = new FakeIndex();
        Map<String, AttributeValue> noDue = valid("D", 1);
        noDue.remove("due_at");
        index.items.add(noDue);
        index.items.add(valid("V", 2));
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 1, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("V");
        assertThat(observer.skipped).containsExactly("OUTBOX#D");
        assertThat(index.quarantineUpdates()).isEqualTo(1);
    }

    @Test
    void anUnknownStatusIsSkippedAndNeverQuarantined() {
        // 버전 차이로 볼 수 있는 값은 격리하지 않는다. 건너뛰고 알리며, 색인에 그대로 둔다.
        FakeIndex index = new FakeIndex();
        Map<String, AttributeValue> future = valid("U", 1);
        future.put("status", s("RETIRED_IN_A_LATER_VERSION"));
        index.items.add(future);
        index.items.add(valid("V", 2));
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 1, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("V");
        assertThat(observer.skipped).containsExactly("OUTBOX#U");
        assertThat(index.quarantineUpdates()).isZero();
        assertThat(index.byId("U").get("gsi_pk").s()).isEqualTo("DUE#0");
    }

    @Test
    void aFailedQuarantineStopsFurtherQuarantinesInThatCall() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> b1 = broken("B1", 1);
        Map<String, AttributeValue> b2 = broken("B2", 2);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(b1, b2, valid("V", 3))).build());
        when(client.getItem(any(GetItemRequest.class))).thenAnswer(invocation -> {
            String pk = ((GetItemRequest) invocation.getArgument(0)).key().get("pk").s();
            return GetItemResponse.builder().item(pk.equals("OUTBOX#B1") ? b1 : b2).build();
        });
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkClientException.create("simulated quarantine failure"))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("V");
        assertThat(observer.quarantineFailed).containsExactly("OUTBOX#B1");
        assertThat(observer.skipped).containsExactly("OUTBOX#B1", "OUTBOX#B2");
        verify(client, times(2)).transactWriteItems(any(TransactWriteItemsRequest.class)); // B1 실패 + V 임대
        verify(client, times(1)).getItem(any(GetItemRequest.class));                        // B2는 다시 읽지 않는다
    }

    // ---- 격리 복구 -------------------------------------------------------------------------

    @Test
    void releaseQuarantinedRestoresAFixedItemToTheDueIndex() {
        FakeIndex index = new FakeIndex();
        index.items.add(broken("Q", 1));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                new RecordingObserver());
        adapter.claimDue(NOW, 1, "relay-1");
        assertThat(index.byId("Q").get("gsi_pk").s()).isEqualTo("QUARANTINE");

        index.byId("Q").put("payload", s("{}")); // 운영자가 원본을 고쳤다

        assertThat(adapter.releaseQuarantined("Q")).isTrue();
        assertThat(index.byId("Q").get("gsi_pk").s()).isEqualTo("DUE#0");
        assertThat(index.byId("Q").get("gsi_sk").s()).isEqualTo("2026-12-21T23:00:01.000Z#Q");
        assertThat(adapter.claimDue(NOW, 1, "relay-1")).extracting(ClaimedEvent::eventId).containsExactly("Q");
    }

    @Test
    void releaseQuarantinedRefusesWhileTheItemIsStillBroken() {
        FakeIndex index = new FakeIndex();
        index.items.add(broken("Q", 1));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                new RecordingObserver());
        adapter.claimDue(NOW, 1, "relay-1");
        long writesBefore = index.updates.size();

        assertThat(adapter.releaseQuarantined("Q")).isFalse();
        assertThat(index.byId("Q").get("gsi_pk").s()).isEqualTo("QUARANTINE");
        assertThat(index.updates).hasSize((int) writesBefore);
    }

    @Test
    void theRereadForAQuarantineDecisionIsAConsistentRead() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> b = broken("C1", 1);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().items(List.of(b)).build());
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(b).build());
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new RecordingObserver());

        adapter.claimDue(NOW, 10, "relay-1");

        ArgumentCaptor<GetItemRequest> captor = ArgumentCaptor.forClass(GetItemRequest.class);
        verify(client).getItem(captor.capture());
        assertThat(captor.getValue().consistentRead()).isTrue();
    }

    @Test
    void aReadFailureDuringTheRecheckIsReportedAndTheClaimStillLeasesTheNeighbour() {
        // 포트 계약: 격리 재확인 실패는 claim 예외가 아니다. quarantineFailed로만 드러나고 뒤 건은 임대된다.
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder()
                .items(List.of(broken("BROKEN", 1), valid("OK", 2))).build());
        when(client.getItem(any(GetItemRequest.class))).thenThrow(SdkClientException.create("simulated read failure"));
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        RecordingObserver observer = new RecordingObserver();
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY, observer);

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 10, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("OK");
        assertThat(observer.quarantineFailed).containsExactly("OUTBOX#BROKEN");
        verify(client, never()).transactWriteItems(ArgumentMatchers.argThat((TransactWriteItemsRequest r) ->
                r.transactItems().get(0).update() != null
                        && r.transactItems().get(0).update().updateExpression().contains("#qgp")));
    }

    @Test
    void releaseRefusesAHealthyItemThatIsNotInTheQuarantinePartition() {
        FakeIndex index = new FakeIndex();
        index.items.add(valid("V", 1));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                new RecordingObserver());
        long before = index.updates.size();

        assertThat(adapter.releaseQuarantined("V")).isFalse();
        assertThat(index.updates).hasSize((int) before);
        assertThat(index.byId("V").get("gsi_pk").s()).isEqualTo("DUE#0");
    }

    @Test
    void releaseRewritesAMillisecondLessDueAtInTheLeaseFormat() {
        // 밀리초 없는 due_at은 임대 조건과 맞지 않아 영영 임대되지 않는다. 복구 때 같은 형식으로 고쳐 쓴다.
        FakeIndex index = new FakeIndex();
        index.items.add(broken("Q", 1));
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(clientOver(index), "t", "outbox-due", 1, POLICY,
                new RecordingObserver());
        adapter.claimDue(NOW, 1, "relay-1");
        index.byId("Q").put("payload", s("{}"));
        index.byId("Q").put("due_at", s("2026-12-21T23:00:01Z"));

        assertThat(adapter.releaseQuarantined("Q")).isTrue();
        assertThat(index.byId("Q").get("due_at").s()).isEqualTo("2026-12-21T23:00:01.000Z");
        assertThat(index.byId("Q").get("gsi_sk").s()).isEqualTo("2026-12-21T23:00:01.000Z#Q");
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

    @Test
    void theOperatorListingFollowsTheCursorToASecondPage() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        Map<String, AttributeValue> lastKey = Map.of("pk", s("OUTBOX#Q1"), "sk", s("META"),
                "gsi_pk", s("QUARANTINE"), "gsi_sk", s("2026-12-22T00:00:00.000Z#Q1"));
        when(client.query(any(QueryRequest.class))).thenAnswer(invocation -> {
            QueryRequest request = invocation.getArgument(0);
            if (request.expressionAttributeValues().containsKey(":cursor")) {
                return QueryResponse.builder().items(List.of(broken("Q2", 2))).build();
            }
            return QueryResponse.builder().items(List.of(broken("Q1", 1))).lastEvaluatedKey(lastKey).build();
        });
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, "t", "outbox-due", 1, POLICY,
                new RecordingObserver());

        DynamoOutboxAdapter.QuarantinedPage first = adapter.listQuarantined(null, 1);
        DynamoOutboxAdapter.QuarantinedPage second = adapter.listQuarantined(first.nextCursor(), 1);

        assertThat(first.keys()).containsExactly("OUTBOX#Q1");
        assertThat(second.keys()).containsExactly("OUTBOX#Q2");
        assertThat(second.nextCursor()).isNull();
        ArgumentCaptor<QueryRequest> captor = ArgumentCaptor.forClass(QueryRequest.class);
        verify(client, times(2)).query(captor.capture());
        assertThat(captor.getAllValues().get(1).expressionAttributeValues().get(":cursor").s())
                .isEqualTo("2026-12-22T00:00:00.000Z#Q1");
    }
}
