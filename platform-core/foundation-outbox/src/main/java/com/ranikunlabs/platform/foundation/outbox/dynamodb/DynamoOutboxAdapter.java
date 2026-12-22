package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Conflict;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome;
import com.ranikunlabs.platform.foundation.dynamo.TransactionStoreException;
import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.FailureOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxAppendPort;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxRecord;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.OutboxStatus;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB 저장소의 Outbox 어댑터. 조건부 쓰기 규칙은 {@code foundation-dynamo}의 {@link DynamoTransactions}를 쓴다.
 *
 * <h2>항목 구조</h2>
 * <p>키는 {@code pk = OUTBOX#<eventId>}, {@code sk = META}다. 집을 수 있는 건(PENDING·RETRY_WAIT·LEASED)만
 * 희소 색인 속성 {@code gsi_pk = DUE#<shard>}, {@code gsi_sk = <dueAt 밀리초 ISO>#<eventId>}를 가진다.
 * 발행 완료·DEAD가 되면 두 속성과 {@code due_at}을 지운다. 색인 이름과 샤드 수는 호출자가 명시한다.
 *
 * <h2>기록</h2>
 * <p>{@link #stage}는 호출자의 {@code TransactWriteItems} 목록에 Put을 더한다. 커밋은 호출자가 업무 쓰기와 함께 한다.
 * 같은 eventId가 있으면 {@code attribute_not_exists} 조건이 트랜잭션 전체를 취소한다.
 *
 * <h2>임대·세대</h2>
 * <p>claim·발행 완료·실패 기록은 모두 "읽은 스냅샷과 같은가"를 조건으로 건 단일 항목 트랜잭션이다.
 * claim은 {@code status·fence·due_at}이 읽은 값과 같을 때만 세대를 올린다. 그래서 두 릴레이가 같은 건을 둘 다 얻지 못한다.
 * 색인 조회는 최종 일관성이라 낡은 후보가 나올 수 있다. 그 후보는 조건에서 실패하여 건너뛴다.
 */
public final class DynamoOutboxAdapter implements OutboxAppendPort<List<TransactWriteItem>>, OutboxRelayPort {

    private static final String ATTR_PK = "pk";
    private static final String ATTR_SK = "sk";
    private static final String SK_META = "META";
    private static final String KEY_PREFIX = "OUTBOX#";
    private static final String SHARD_PREFIX = "DUE#";
    private static final int REASON_MAX_CHARS = 512;

    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);
    /**
     * 정렬 키 상한. 허용 eventId 문자는 모두 '~'(0x7E)보다 작으므로 "시각#~"는 같은 시각의 모든 항목보다 크고
     * 다른 시각의 항목과는 시각 문자열로만 갈린다. 시각은 고정폭 밀리초 형식이라 사전순이 곧 시간순이다.
     */
    private static final String BOUND_SUFFIX = "#~";

    private final DynamoDbClient client;
    private final DynamoTransactions transactions;
    private final String table;
    private final String dueIndex;
    private final int shardCount;
    private final OutboxPolicy policy;
    private final OutboxObserver observer;

    /** 건너뛴 항목과 중단된 claim을 호출자가 관측하는 창구. 조용히 삼키지 않기 위해 필수다. */
    public interface OutboxObserver {
        /** 항목이 깨져 건너뛰었다(예: payload 없음). 뒤 항목과 뒤 샤드는 계속 처리한다. */
        void itemSkipped(String key, RuntimeException cause);

        /** 저장소 예외로 claim을 멈췄다. 이미 임대한 {@code claimedSoFar}건은 호출자에게 돌려준다. */
        void claimStopped(RuntimeException cause, int claimedSoFar);
    }

    /**
     * @param table 항목을 둘 테이블. 호출자 소유이며 이 모듈은 만들거나 바꾸지 않는다.
     * @param dueIndex 희소 색인(gsi_pk, gsi_sk)을 가진 보조 색인. 투영은 ALL이어야 한다.
     * @param shardCount 색인 샤드 수(1 이상). claim은 샤드를 차례로 조회하므로 키우면 조회 비용이 는다.
     * @param policy 재시도·임대 정책. 모든 값은 호출자가 명시한다.
     * @param observer 건너뛴 항목과 중단된 claim을 받는다. 필수다.
     */
    public DynamoOutboxAdapter(DynamoDbClient client, String table, String dueIndex, int shardCount,
                               OutboxPolicy policy, OutboxObserver observer) {
        this.client = Objects.requireNonNull(client, "client");
        this.table = requireText(table, "table");
        this.dueIndex = requireText(dueIndex, "dueIndex");
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be at least 1 (no hidden default)");
        }
        this.shardCount = shardCount;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.observer = Objects.requireNonNull(observer, "observer");
        // 재시도 간격 0. 충돌 재시도는 발행 완료·실패 기록에만 쓴다(runMark).
        this.transactions = new DynamoTransactions(client, 0);
    }

    // ---- 기록 ------------------------------------------------------------------------------

    @Override
    public void stage(List<TransactWriteItem> transaction, OutboxEvent event) {
        Objects.requireNonNull(transaction, "transaction");
        Objects.requireNonNull(event, "event");
        transaction.add(DynamoTransactions.put(table,
                toItem(event, OutboxStatus.PENDING, 0, 0, event.createdAt(), null, null, null),
                "attribute_not_exists(#pk)", Map.of("#pk", ATTR_PK), Map.of()));
    }

    @Override
    public AppendOutcome appendIdempotent(OutboxEvent event) {
        List<TransactWriteItem> items = new ArrayList<>();
        stage(items, event);
        Outcome outcome = transactions.execute(items, newToken());
        if (outcome instanceof Committed) {
            return AppendOutcome.APPENDED;
        }
        if (outcome instanceof ConditionFailed) {
            OutboxRecord existing = find(event.eventId()).orElseThrow(() -> new TransactionStoreException(
                    "append condition failed but the item is not visible to a consistent read", null));
            return existing.event().contentHash().equals(event.contentHash())
                    ? AppendOutcome.ALREADY_PRESENT_SAME_CONTENT
                    : AppendOutcome.CONFLICT_DIFFERENT_CONTENT;
        }
        // 충돌은 아무 것도 쓰지 않았지만 이 호출은 재시도하지 않는다. 결과를 확정하지 못했으므로 실패로 끝낸다.
        throw new TransactionStoreException("append conflicted and was not retried; outcome not determined", null);
    }

    // ---- 릴레이 ----------------------------------------------------------------------------

    @Override
    public List<ClaimedEvent> claimDue(Instant now, int limit, String relayId) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(relayId, "relayId");
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        Instant truncatedNow = now.truncatedTo(ChronoUnit.MILLIS);
        String bound = TIME.format(truncatedNow) + BOUND_SUFFIX;
        // 건마다 저장소에 커밋되므로(임대 기록) 이미 임대한 건을 잃지 않도록 예외 시 지금까지의 결과를 돌려준다.
        List<ClaimedEvent> claimed = new ArrayList<>();
        try {
            for (int shard = 0; shard < shardCount && claimed.size() < limit; shard++) {
                QueryResponse page = client.query(QueryRequest.builder()
                        .tableName(table)
                        .indexName(dueIndex)
                        .keyConditionExpression("#gp = :gp AND #gs <= :bound")
                        .expressionAttributeNames(Map.of("#gp", "gsi_pk", "#gs", "gsi_sk"))
                        .expressionAttributeValues(Map.of(
                                ":gp", s(SHARD_PREFIX + shard),
                                ":bound", s(bound)))
                        .limit(limit - claimed.size())
                        .build());
                for (Map<String, AttributeValue> item : page.items()) {
                    if (claimed.size() >= limit) {
                        break;
                    }
                    OutboxRecord record;
                    try {
                        record = fromItem(item);
                    } catch (RuntimeException corrupt) {
                        // 깨진 항목 한 건만 건너뛴다. 뒤 항목과 뒤 샤드는 막지 않는다. 관측 창구로 알린다.
                        observer.itemSkipped(itemKey(item), corrupt);
                        continue;
                    }
                    if (!isClaimable(record, truncatedNow)) {
                        continue;
                    }
                    if (record.attempt() >= policy.maxAttempts()) {
                        // 한도에 닿은 만료 임대는 다시 주지 않고 DEAD로 끝낸다. 조건 실패면 다른 실행이 이미 바꾼 것이다.
                        casUpdate(deadUpdate(record, "attempt limit reached before lease expiry"));
                        continue;
                    }
                    Instant leaseUntil = truncatedNow.plus(policy.leaseDuration()).truncatedTo(ChronoUnit.MILLIS);
                    if (casUpdate(leaseUpdate(record, leaseUntil, relayId))) {
                        claimed.add(new ClaimedEvent(record.event(), record.fence() + 1, record.attempt() + 1, leaseUntil));
                    }
                }
            }
        } catch (RuntimeException storageFailure) {
            if (claimed.isEmpty()) {
                // 한 건도 임대하지 못했다면 실패를 그대로 알린다. 호출자는 다시 시도할 수 있다.
                throw storageFailure;
            }
            observer.claimStopped(storageFailure, claimed.size());
        }
        return claimed;
    }

    private static String itemKey(Map<String, AttributeValue> item) {
        AttributeValue pk = item.get(ATTR_PK);
        return pk == null || pk.s() == null ? "<pk 없음>" : pk.s();
    }

    @Override
    public boolean markPublished(ClaimedEvent claimed, Instant now) {
        Objects.requireNonNull(claimed, "claimed");
        Instant at = now.truncatedTo(ChronoUnit.MILLIS);
        Outcome outcome = runMark(DynamoTransactions.update(table,
                keyOf(claimed.eventId()),
                "SET #st = :pub, #pubAt = :at REMOVE #due, #gp, #gs",
                "#st = :expSt AND #fence = :expFence",
                Map.of("#st", "status", "#pubAt", "published_at", "#due", "due_at",
                        "#gp", "gsi_pk", "#gs", "gsi_sk", "#fence", "fence"),
                Map.of(":pub", s(OutboxStatus.PUBLISHED.name()), ":at", s(TIME.format(at)),
                        ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(claimed.fence()))
        ));
        return outcome instanceof Committed;
    }

    @Override
    public FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason) {
        Objects.requireNonNull(claimed, "claimed");
        Instant at = now.truncatedTo(ChronoUnit.MILLIS);
        String clipped = clip(reason);
        if (claimed.attempt() >= policy.maxAttempts()) {
            Outcome outcome = runMark(DynamoTransactions.update(table,
                    keyOf(claimed.eventId()),
                    "SET #st = :dead, #err = :err REMOVE #due, #gp, #gs",
                    "#st = :expSt AND #fence = :expFence",
                    Map.of("#st", "status", "#err", "last_error", "#due", "due_at",
                            "#gp", "gsi_pk", "#gs", "gsi_sk", "#fence", "fence"),
                    Map.of(":dead", s(OutboxStatus.DEAD.name()), ":err", s(clipped),
                            ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(claimed.fence()))
            ));
            return outcome instanceof Committed ? new FailureOutcome.Dead() : new FailureOutcome.LostLease();
        }
        Instant nextAt = at.plus(policy.backoffAfterFailure(claimed.attempt())).truncatedTo(ChronoUnit.MILLIS);
        Outcome outcome = runMark(DynamoTransactions.update(table,
                keyOf(claimed.eventId()),
                "SET #st = :rw, #due = :next, #err = :err, #gp = :gp, #gs = :gs",
                "#st = :expSt AND #fence = :expFence",
                Map.of("#st", "status", "#due", "due_at", "#err", "last_error",
                        "#gp", "gsi_pk", "#gs", "gsi_sk", "#fence", "fence"),
                Map.of(":rw", s(OutboxStatus.RETRY_WAIT.name()), ":next", s(TIME.format(nextAt)),
                        ":err", s(clipped),
                        ":gp", s(shardKey(claimed.eventId())),
                        ":gs", s(TIME.format(nextAt) + "#" + claimed.eventId()),
                        ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(claimed.fence()))
        ));
        return outcome instanceof Committed
                ? new FailureOutcome.RetryScheduled(nextAt)
                : new FailureOutcome.LostLease();
    }

    @Override
    public Optional<OutboxRecord> find(String eventId) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder()
                .tableName(table)
                .key(keyOf(eventId))
                .consistentRead(true)
                .build()).item();
        return item == null || item.isEmpty() ? Optional.empty() : Optional.of(fromItem(item));
    }

    // ---- 내부: 조건부 갱신 ------------------------------------------------------------------

    /**
     * 읽은 스냅샷과 같을 때만 갱신한다. 조건 실패와 충돌은 "쓰지 않았다"는 뜻이므로 false로 건너뛴다.
     * claim 경로에서만 쓴다. 충돌을 다시 시도하지 않는 이유는 다음 claim이 최신 상태를 다시 읽기 때문이다.
     */
    private boolean casUpdate(TransactWriteItem item) {
        Outcome outcome = transactions.execute(List.of(item), newToken());
        return outcome instanceof Committed;
    }

    /**
     * 발행 완료·실패 기록. 충돌은 같은 요청으로 재시도하고, 그래도 확정하지 못하면 예외로 끝낸다(거짓 결과 금지).
     */
    private Outcome runMark(TransactWriteItem item) {
        Outcome outcome = transactions.executeWithRetry(List.of(item), newToken());
        if (outcome instanceof Conflict) {
            throw new TransactionStoreException("outbox mark conflicted after retries; outcome not determined", null);
        }
        return outcome;
    }

    private TransactWriteItem leaseUpdate(OutboxRecord record, Instant leaseUntil, String relayId) {
        String leaseKey = TIME.format(leaseUntil);
        return DynamoTransactions.update(table,
                keyOf(record.event().eventId()),
                "SET #st = :leased, #att = :att, #fence = :fence, #due = :due, #owner = :owner, #gp = :gp, #gs = :gs",
                "#st = :expSt AND #fence = :expFence AND #due = :expDue",
                Map.of("#st", "status", "#att", "attempt", "#fence", "fence", "#due", "due_at",
                        "#owner", "owner", "#gp", "gsi_pk", "#gs", "gsi_sk"),
                Map.of(":leased", s(OutboxStatus.LEASED.name()),
                        ":att", n(record.attempt() + 1L),
                        ":fence", n(record.fence() + 1L),
                        ":due", s(leaseKey),
                        ":owner", s(relayId),
                        ":gp", s(shardKey(record.event().eventId())),
                        ":gs", s(leaseKey + "#" + record.event().eventId()),
                        ":expSt", s(record.status().name()),
                        ":expFence", n(record.fence()),
                        ":expDue", s(TIME.format(record.dueAt())))
        );
    }

    private TransactWriteItem deadUpdate(OutboxRecord record, String reason) {
        return DynamoTransactions.update(table,
                keyOf(record.event().eventId()),
                "SET #st = :dead, #err = :err REMOVE #due, #gp, #gs",
                "#st = :expSt AND #fence = :expFence AND #due = :expDue",
                Map.of("#st", "status", "#err", "last_error", "#fence", "fence", "#due", "due_at",
                        "#gp", "gsi_pk", "#gs", "gsi_sk"),
                Map.of(":dead", s(OutboxStatus.DEAD.name()), ":err", s(clip(reason)),
                        ":expSt", s(record.status().name()),
                        ":expFence", n(record.fence()),
                        ":expDue", s(TIME.format(record.dueAt())))
        );
    }

    // ---- 내부: 항목 모양 ---------------------------------------------------------------------

    private Map<String, AttributeValue> toItem(OutboxEvent event, OutboxStatus status, int attempt, long fence,
                                               Instant dueAt, Instant publishedAt, String owner, String lastError) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(ATTR_PK, s(KEY_PREFIX + event.eventId()));
        item.put(ATTR_SK, s(SK_META));
        item.put("event_id", s(event.eventId()));
        item.put("event_type", s(event.eventType()));
        item.put("partition_key", s(event.partitionKey()));
        item.put("payload", s(event.payload()));
        item.put("created_at", s(TIME.format(event.createdAt())));
        item.put("status", s(status.name()));
        item.put("attempt", n(attempt));
        item.put("fence", n(fence));
        if (dueAt != null) {
            item.put("due_at", s(TIME.format(dueAt)));
            item.put("gsi_pk", s(shardKey(event.eventId())));
            item.put("gsi_sk", s(TIME.format(dueAt) + "#" + event.eventId()));
        }
        if (publishedAt != null) {
            item.put("published_at", s(TIME.format(publishedAt)));
        }
        if (owner != null) {
            item.put("owner", s(owner));
        }
        if (lastError != null) {
            item.put("last_error", s(lastError));
        }
        return item;
    }

    private OutboxRecord fromItem(Map<String, AttributeValue> item) {
        OutboxEvent event = new OutboxEvent(
                str(item, "event_id"),
                str(item, "event_type"),
                str(item, "partition_key"),
                str(item, "payload"),
                Instant.parse(str(item, "created_at")));
        return new OutboxRecord(
                event,
                OutboxStatus.valueOf(str(item, "status")),
                Integer.parseInt(num(item, "attempt")),
                Long.parseLong(num(item, "fence")),
                optionalInstant(item, "due_at"),
                optionalInstant(item, "published_at"),
                optionalStr(item, "owner"),
                optionalStr(item, "last_error"));
    }

    private static Instant optionalInstant(Map<String, AttributeValue> item, String key) {
        String value = optionalStr(item, key);
        return value == null ? null : Instant.parse(value);
    }

    private static String optionalStr(Map<String, AttributeValue> item, String key) {
        AttributeValue value = item.get(key);
        return value == null ? null : value.s();
    }

    private static String str(Map<String, AttributeValue> item, String key) {
        String value = optionalStr(item, key);
        if (value == null) {
            // 항목이 깨졌다면 추측하지 않는다(fail-closed).
            throw new TransactionStoreException("corrupt outbox item: missing " + key, null);
        }
        return value;
    }

    private static String num(Map<String, AttributeValue> item, String key) {
        AttributeValue value = item.get(key);
        if (value == null || value.n() == null) {
            throw new TransactionStoreException("corrupt outbox item: missing number " + key, null);
        }
        return value.n();
    }

    // ---- 내부: 판정·키 ----------------------------------------------------------------------

    private static boolean isClaimable(OutboxRecord record, Instant now) {
        return switch (record.status()) {
            case PENDING, RETRY_WAIT -> !record.dueAt().isAfter(now);
            case LEASED -> record.dueAt().isBefore(now);
            case PUBLISHED, DEAD -> false;
        };
    }

    private Map<String, AttributeValue> keyOf(String eventId) {
        return Map.of(ATTR_PK, s(KEY_PREFIX + eventId), ATTR_SK, s(SK_META));
    }

    private String shardKey(String eventId) {
        return SHARD_PREFIX + Math.floorMod(eventId.hashCode(), shardCount);
    }

    private static String newToken() {
        return UUID.randomUUID().toString();
    }

    private static String clip(String reason) {
        if (reason == null) {
            return "";
        }
        return reason.length() <= REASON_MAX_CHARS ? reason : reason.substring(0, REASON_MAX_CHARS);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
