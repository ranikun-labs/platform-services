package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Conflict;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome;
import com.ranikunlabs.platform.foundation.dynamo.TransactionStoreException;
import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.DeadPage;
import com.ranikunlabs.platform.foundation.outbox.FailureOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxAppendPort;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxRecord;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.OutboxSortKey;
import com.ranikunlabs.platform.foundation.outbox.OutboxStatus;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DynamoDB 저장소의 Outbox 어댑터. 조건부 쓰기 규칙은 {@code foundation-dynamo}의 {@link DynamoTransactions}를 쓴다.
 *
 * <h2>항목 구조</h2>
 * <p>키는 {@code pk = OUTBOX#<eventId>}, {@code sk = META}다. 색인 속성 {@code gsi_pk}·{@code gsi_sk}를 다음처럼 쓴다.
 * <ul>
 *   <li>집을 수 있는 건(PENDING·RETRY_WAIT·LEASED): {@code gsi_pk = DUE#<shard>}, {@code gsi_sk = <dueAt>#<eventId>}</li>
 *   <li>DEAD 건: {@code gsi_pk = DEAD}, {@code gsi_sk = <DEAD 전환 시각>#<eventId>}. 같은 보조 색인을 쓰므로 Scan이 없다</li>
 *   <li>PUBLISHED 건: 두 속성 없음(희소)</li>
 * </ul>
 * 색인 이름과 샤드 수는 호출자가 명시한다. 기본값은 없다.
 *
 * <h2>기록</h2>
 * <p>{@link #stage}는 호출자의 {@code TransactWriteItems} 목록에 Put을 더한다. 같은 eventId가 있으면 조건이 전체를 취소한다.
 *
 * <h2>임대·세대</h2>
 * <p>claim·발행 완료·실패·재처리는 모두 "읽은 스냅샷과 같은가"를 조건으로 건 단일 항목 트랜잭션이다.
 * 색인 조회는 최종 일관성이라 낡은 후보가 나올 수 있다. 그 후보는 조건에서 실패해 건너뛴다.
 *
 * <h2>claim 순회</h2>
 * <p>시작 샤드는 호출마다 한 칸씩 돈다(샤드 기아 방지). 샤드 안에서는 페이지를 따라 읽는다.
 * 한 호출이 읽는 페이지 수는 {@code maxPagesPerClaim}으로 제한한다. 상한에 닿으면 그때까지 임대한 건만 돌려주고 끝낸다.
 * 색인 투영이 깨져 보이면 일관된 읽기로 다시 확인한다. 그때도 명백히 깨졌을 때만 격리 파티션으로 옮기므로 다음 호출에는 다시 읽히지 않는다.
 * 저장소 오류는 부분 반환 규칙을 따른다({@link OutboxRelayPort#claimDue}).
 */
public final class DynamoOutboxAdapter implements OutboxAppendPort<List<TransactWriteItem>>, OutboxRelayPort {

    private static final String ATTR_PK = "pk";
    private static final String ATTR_SK = "sk";
    private static final String SK_META = "META";
    private static final String KEY_PREFIX = "OUTBOX#";
    private static final String SHARD_PREFIX = "DUE#";
    private static final String DEAD_PARTITION = "DEAD";
    /** 깨진 항목을 옮기는 격리 파티션. DEAD와 달리 claim도 DEAD 목록도 이 값을 읽지 않는다. */
    private static final String QUARANTINE_PARTITION = "QUARANTINE";
    /**
     * 격리 판정에 쓰인 속성. 격리 쓰기는 다시 읽은 항목에서 이 속성들의 값(또는 부재)이 그대로일 때만 옮긴다.
     * payload는 큰 값이므로 존재 여부만 확인한다.
     */
    private static final List<String> JUDGED_ATTRS = List.of("event_id", "event_type", "partition_key", "payload",
            "created_at", "status", "attempt", "fence", "due_at", "published_at", "gsi_pk", "gsi_sk");
    private static final Set<String> EXISTENCE_ONLY = Set.of("payload");
    private static final int REASON_MAX_CHARS = 512;

    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);
    /** 정렬 키 상한. 허용 eventId 문자는 모두 '~'(0x7E)보다 작으므로 "시각#~"는 같은 시각의 모든 항목보다 크다. */
    private static final String BOUND_SUFFIX = "#~";

    /** 건너뛴 항목과 중단된 claim을 호출자가 관측하는 창구. 조용히 삼키지 않기 위해 필수다. */
    public interface OutboxObserver {
        /**
         * 항목이 깨져 건너뛰었다(예: payload 없음). 뒤 항목과 뒤 샤드는 계속 처리한다.
         * 격리 쓰기 성공 여부와 무관하게 먼저 알린다. 격리 실패는 {@link #quarantineFailed}로 따로 알린다.
         * 이 메서드는 예외를 던지지 말 것. 던져도 claim 결과에는 영향이 없도록 어댑터가 삼킨다.
         */
        void itemSkipped(String key, RuntimeException cause);

        /**
         * 깨진 항목을 색인에서 격리하지 못했다(저장소 실패). 항목은 색인에 남아 다음 claim에서 다시 읽힌다.
         * 조건 불일치(다른 워커가 먼저 바꿈)는 실패가 아니므로 알리지 않는다.
         */
        void quarantineFailed(String key, RuntimeException cause);

        /**
         * 한 claim이 페이지 상한({@code maxPagesPerClaim})에 닿아 여기서 끝냈다. 아직 읽지 않은 건은 다음 호출이 이어서 처리한다.
         * 상한에 자주 닿으면 색인에 깨진 항목·낡은 임대가 쌓였다는 신호다.
         */
        void pageLimitReached(int pagesRead, int claimedSoFar);

        /**
         * 저장소 예외로 claim을 멈췄다. 이미 임대한 {@code claimedSoFar}건은 호출자에게 돌려준다.
         * 이 메서드는 예외를 던지지 말 것. 던져도 claim 결과에는 영향이 없도록 어댑터가 삼킨다.
         */
        void claimStopped(RuntimeException cause, int claimedSoFar);
    }

    /** 격리된 항목의 키 한 페이지. {@code keys}는 기본 키 {@code pk} 값이다. 원본 속성은 항목에 그대로 있다. */
    public record QuarantinedPage(List<String> keys, String nextCursor) {
        public QuarantinedPage {
            keys = List.copyOf(keys);
        }
    }

    /**
     * claim 한 번이 읽을 수 있는 색인 페이지 상한의 기본값. 상한 × (페이지 조회 + 건당 쓰기) 시간이
     * 임대 시간(leaseDuration)보다 충분히 짧아야 한다(README "상한과 임대 시간").
     */
    public static final int DEFAULT_MAX_PAGES_PER_CLAIM = 10;

    /**
     * 페이지 크기의 하한. 실제 페이지 크기는 max(limit, MIN_PAGE_SIZE)다. 근거: 임대 수가 1이어도 한 페이지에서 여러 항목을
     * 보아야 임대 불가 항목이 몰린 앞부분을 한 번의 조회로 넘길 수 있다. 한 호출이 읽는 항목 상한은
     * {@code maxPagesPerClaim × pageSize}이다. 기본값은 10 × 25 = 250건이다.
     */
    public static final int MIN_PAGE_SIZE = 25;

    private final DynamoDbClient client;
    private final DynamoTransactions transactions;
    private final String table;
    private final String dueIndex;
    private final int shardCount;
    private final OutboxPolicy policy;
    private final OutboxObserver observer;
    private final int maxPagesPerClaim;
    private final AtomicInteger nextStartShard;
    /**
     * 샤드별 재개 위치(힌트). 상한에 걸려 멈춘 뒤 다음 호출이 여기서 이어 읽는다. 이 인스턴스 메모리에만 있다.
     * 정합성에는 쓰지 않는다(임대는 항목별 조건부 갱신이 맡는다). 콜드 스타트·재배포로 사라지며 한계는 README에 적는다.
     */
    private final Map<Integer, Map<String, AttributeValue>> resumeAt = new ConcurrentHashMap<>();

    /**
     * 기본 페이지 상한({@link #DEFAULT_MAX_PAGES_PER_CLAIM})으로 만든다.
     *
     * @param table 항목을 둘 테이블. 호출자 소유이며 이 모듈은 만들거나 바꾸지 않는다.
     * @param dueIndex 색인 속성(gsi_pk, gsi_sk)을 가진 보조 색인. 투영은 ALL이어야 한다.
     * @param shardCount 색인 샤드 수(1 이상).
     * @param policy 재시도·임대 정책. 모든 값은 호출자가 명시한다.
     * @param observer 건너뛴 항목과 중단된 claim을 받는다. 필수다.
     */
    public DynamoOutboxAdapter(DynamoDbClient client, String table, String dueIndex, int shardCount,
                               OutboxPolicy policy, OutboxObserver observer) {
        this(client, table, dueIndex, shardCount, policy, observer, DEFAULT_MAX_PAGES_PER_CLAIM);
    }

    /**
     * @param maxPagesPerClaim claim 한 번이 읽는 색인 페이지 수의 상한(1 이상). 닿으면 그때까지 임대한 건만 돌려준다.
     *                         상한 없는 claim은 깨진 항목이 많을 때 호출 시간을 늘리고 임대 만료 뒤 중복 발행을 만든다.
     */
    public DynamoOutboxAdapter(DynamoDbClient client, String table, String dueIndex, int shardCount,
                               OutboxPolicy policy, OutboxObserver observer, int maxPagesPerClaim) {
        this(client, table, dueIndex, shardCount, policy, observer, maxPagesPerClaim,
                ThreadLocalRandom.current().nextInt());
    }

    /**
     * 시작 샤드 시드까지 주입한다. 시험에서 샤드 순서를 결정적으로 만들 때만 쓴다.
     * 시작 샤드는 생성 시 정해지고 호출마다 한 칸씩 돈다(README 한계: 단발 실행에서는 확률적 완화다).
     */
    DynamoOutboxAdapter(DynamoDbClient client, String table, String dueIndex, int shardCount,
                        OutboxPolicy policy, OutboxObserver observer, int maxPagesPerClaim, int startShardSeed) {
        this.nextStartShard = new AtomicInteger(startShardSeed);
        this.client = Objects.requireNonNull(client, "client");
        this.table = requireText(table, "table");
        this.dueIndex = requireText(dueIndex, "dueIndex");
        if (shardCount < 1) {
            throw new IllegalArgumentException("shardCount must be at least 1 (no hidden default)");
        }
        if (maxPagesPerClaim < 1) {
            throw new IllegalArgumentException("maxPagesPerClaim must be at least 1 (an unbounded claim is not allowed)");
        }
        if (maxPagesPerClaim <= shardCount) {
            // 샤드마다 첫 페이지(1단계)를 읽고, 재개 위치로 이어 읽을 예산(상한 − 샤드 수)이 최소 1 있어야 한다.
            // 상한이 샤드 수와 같으면 예산이 0이라 샤드 앞쪽에 막힌 항목이 있으면 뒤 정상 건에 영원히 닿지 못한다.
            throw new IllegalArgumentException("maxPagesPerClaim must be at least shardCount + 1 (each shard needs its first"
                    + " page and at least one more page to resume into; with equal values the resume walk has no budget)");
        }
        this.shardCount = shardCount;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.observer = Objects.requireNonNull(observer, "observer");
        this.maxPagesPerClaim = maxPagesPerClaim;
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
        throw new TransactionStoreException("append conflicted and was not retried; outcome not determined", null);
    }

    // ---- 릴레이 ----------------------------------------------------------------------------

    @Override
    public List<ClaimedEvent> claimDue(Instant now, int limit, String relayId) {
        return claimBatch(now, limit, relayId).claimed();
    }

    @Override
    public ClaimBatch claimBatch(Instant now, int limit, String relayId) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(relayId, "relayId");
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        Instant truncatedNow = now.truncatedTo(ChronoUnit.MILLIS);
        String bound = TIME.format(truncatedNow) + BOUND_SUFFIX;
        // 페이지 크기는 임대 수와 분리한다. 임대 수(limit)를 페이지 크기로 쓰면 limit=1일 때 상한 10페이지가 10건뿐이다.
        int pageSize = Math.max(limit, MIN_PAGE_SIZE);
        int start = Math.floorMod(nextStartShard.getAndIncrement(), shardCount);
        List<ClaimedEvent> claimed = new ArrayList<>();
        int pagesRead = 0;
        ClaimCall call = new ClaimCall();
        // 이번 호출 안의 샤드별 "첫 페이지 다음" 위치. 1단계에서만 채운다.
        Map<Integer, Map<String, AttributeValue>> firstPageNext = new HashMap<>();
        boolean[] exhausted = new boolean[shardCount];
        boolean capped = false;
        try {
            // 1단계: 샤드마다 첫 페이지를 항상 처음부터 읽는다. 앞쪽에 새로 온 정상 건을 매 호출 본다.
            // 생성자가 상한 ≥ 샤드 수 + 1을 강제하므로 이 단계는 상한 안에 항상 들어가고 2단계 예산이 남는다.
            for (int k = 0; k < shardCount && claimed.size() < limit; k++) {
                int shard = (start + k) % shardCount;
                QueryResponse page = queryShard(shard, bound, null, pageSize);
                pagesRead++;
                for (Map<String, AttributeValue> item : page.items()) {
                    if (claimed.size() >= limit) {
                        break;
                    }
                    leaseOrSkip(item, truncatedNow, relayId, claimed, call);
                }
                if (page.hasLastEvaluatedKey()) {
                    firstPageNext.put(shard, page.lastEvaluatedKey());
                } else {
                    exhausted[shard] = true;
                    resumeAt.remove(shard);
                }
            }
            // 2단계: 남은 페이지 예산을 샤드별 재개 위치부터 라운드 로빈으로 읽는다. 재개 위치가 없으면 첫 페이지 다음부터 읽는다.
            // 끝까지 간 샤드는 재개 위치를 지우고, 다음 호출이 첫 페이지 다음부터 다시 돈다(순환).
            rounds:
            while (claimed.size() < limit) {
                boolean readAny = false;
                for (int k = 0; k < shardCount && claimed.size() < limit; k++) {
                    int shard = (start + k) % shardCount;
                    if (exhausted[shard]) {
                        continue;
                    }
                    // 상한은 호출 전체의 페이지 수다. 닿으면 이미 임대한 건만 돌려주고 알린다.
                    if (pagesRead >= maxPagesPerClaim) {
                        capped = true;
                        notifyPageLimitReached(pagesRead, claimed.size());
                        break rounds;
                    }
                    Map<String, AttributeValue> from = resumeAt.get(shard);
                    if (from != null && from.get("gsi_sk").s().compareTo(bound) > 0) {
                        // 저장한 위치가 이번 호출의 시각 상한보다 뒤다. 색인 조건 밖의 시작 키는 저장소가 거부하므로 버린다.
                        resumeAt.remove(shard);
                        from = null;
                    }
                    if (from == null) {
                        from = firstPageNext.get(shard);
                    }
                    if (from == null) {
                        exhausted[shard] = true;
                        continue;
                    }
                    QueryResponse page = queryShard(shard, bound, from, pageSize);
                    pagesRead++;
                    readAny = true;
                    Map<String, AttributeValue> lastProcessed = null;
                    boolean stoppedAtLimit = false;
                    for (Map<String, AttributeValue> item : page.items()) {
                        if (claimed.size() >= limit) {
                            stoppedAtLimit = true;
                            break;
                        }
                        leaseOrSkip(item, truncatedNow, relayId, claimed, call);
                        lastProcessed = item;
                    }
                    if (stoppedAtLimit && lastProcessed != null) {
                        // 임대 수에 닿아 페이지 중간에서 멈췄다. 남은 항목을 건너뛰지 않도록 처리한 마지막 항목 뒤부터 잇는다.
                        putResume(shard, indexKeyOf(lastProcessed));
                    } else if (page.hasLastEvaluatedKey()) {
                        putResume(shard, page.lastEvaluatedKey());
                    } else {
                        exhausted[shard] = true;
                        resumeAt.remove(shard);
                    }
                }
                if (!readAny) {
                    break;
                }
            }
        } catch (RuntimeException storageFailure) {
            if (claimed.isEmpty()) {
                throw storageFailure;
            }
            notifyStopped(storageFailure, claimed.size());
        }
        return new ClaimBatch(claimed, capped);
    }

    /** 색인의 한 샤드·한 페이지를 읽는다. 시작 위치가 null이면 샤드의 처음부터다. */
    private QueryResponse queryShard(int shard, String bound, Map<String, AttributeValue> exclusiveStart, int pageSize) {
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(table)
                .indexName(dueIndex)
                .keyConditionExpression("#gp = :gp AND #gs <= :bound")
                .expressionAttributeNames(Map.of("#gp", "gsi_pk", "#gs", "gsi_sk"))
                .expressionAttributeValues(Map.of(
                        ":gp", s(SHARD_PREFIX + shard),
                        ":bound", s(bound)))
                .limit(pageSize);
        if (exclusiveStart != null) {
            request.exclusiveStartKey(exclusiveStart);
        }
        return client.query(request.build());
    }

    /** 재개 위치를 저장한다. 키를 만들 수 없으면(속성 누락) 지운다. 다음 호출은 첫 페이지 다음부터 다시 돈다. */
    private void putResume(int shard, Map<String, AttributeValue> key) {
        if (key == null) {
            resumeAt.remove(shard);
        } else {
            resumeAt.put(shard, key);
        }
    }

    /** 항목에서 색인 재개 키(기본 키 + 색인 키)를 만든다. 속성이 없으면 null이다. */
    private static Map<String, AttributeValue> indexKeyOf(Map<String, AttributeValue> item) {
        AttributeValue pk = item.get(ATTR_PK);
        AttributeValue sk = item.get(ATTR_SK);
        AttributeValue gsiPk = item.get("gsi_pk");
        AttributeValue gsiSk = item.get("gsi_sk");
        if (pk == null || sk == null || gsiPk == null || gsiSk == null) {
            return null;
        }
        return Map.of(ATTR_PK, pk, ATTR_SK, sk, "gsi_pk", gsiPk, "gsi_sk", gsiSk);
    }

    private void leaseOrSkip(Map<String, AttributeValue> item, Instant now, String relayId, List<ClaimedEvent> claimed,
                             ClaimCall call) {
        OutboxRecord record;
        try {
            record = fromItem(item);
        } catch (RuntimeException projectionBroken) {
            // 색인 투영이 깨져 보였을 뿐일 수 있다(투영에 payload가 없음, 읽은 뒤 복구됨). 다시 읽고 판단한다.
            Map<String, AttributeValue> healthy = recheckBroken(item, projectionBroken, now, call);
            if (healthy == null) {
                return;
            }
            record = fromItem(healthy);
        }
        if (!isClaimable(record, now)) {
            return;
        }
        if (record.attempt() >= policy.maxAttempts()) {
            // 한도에 닿은 만료 임대는 다시 주지 않고 DEAD로 끝낸다. 마지막 오류 문구는 보존한다.
            casUpdate(deadOnClaimUpdate(record, now));
            return;
        }
        Instant leaseUntil = now.plus(policy.leaseDuration()).truncatedTo(ChronoUnit.MILLIS);
        if (casUpdate(leaseUpdate(record, leaseUntil, relayId))) {
            claimed.add(new ClaimedEvent(record.event(), record.fence() + 1, record.attempt() + 1, leaseUntil));
        }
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
                        ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(claimed.fence()))));
        return outcome instanceof Committed;
    }

    @Override
    public FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason) {
        Objects.requireNonNull(claimed, "claimed");
        Instant at = now.truncatedTo(ChronoUnit.MILLIS);
        String clipped = clip(reason);
        if (claimed.attempt() >= policy.maxAttempts()) {
            Outcome outcome = runMark(deadOnFailureUpdate(claimed.eventId(), at, clipped, claimed.fence()));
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
                        ":gs", s(OutboxSortKey.of(nextAt, claimed.eventId())),
                        ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(claimed.fence()))));
        return outcome instanceof Committed
                ? new FailureOutcome.RetryScheduled(nextAt)
                : new FailureOutcome.LostLease();
    }

    @Override
    public DeadPage listDead(String cursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(table)
                .indexName(dueIndex)
                .limit(limit);
        if (cursor == null) {
            request.keyConditionExpression("#gp = :dead")
                    .expressionAttributeNames(Map.of("#gp", "gsi_pk"))
                    .expressionAttributeValues(Map.of(":dead", s(DEAD_PARTITION)));
        } else {
            request.keyConditionExpression("#gp = :dead AND #gs > :cursor")
                    .expressionAttributeNames(Map.of("#gp", "gsi_pk", "#gs", "gsi_sk"))
                    .expressionAttributeValues(Map.of(":dead", s(DEAD_PARTITION), ":cursor", s(cursor)));
        }
        QueryResponse page = client.query(request.build());
        List<Map<String, AttributeValue>> rawItems = page.items();
        List<OutboxRecord> records = new ArrayList<>();
        for (Map<String, AttributeValue> item : rawItems) {
            try {
                records.add(fromItem(item));
            } catch (RuntimeException corrupt) {
                notifySkipped(itemKey(item), corrupt);
            }
        }
        // DynamoDB는 1MB에서 조회를 끊는다. 개수가 limit보다 적어도 LastEvaluatedKey가 있으면 뒤가 남아 있다.
        // 커서는 응답이 준 마지막 키의 정렬 키다. 항목이 깨져 건너뛰어도 위치는 지나간 것이다.
        String next = page.hasLastEvaluatedKey() ? str(page.lastEvaluatedKey(), "gsi_sk") : null;
        return new DeadPage(records, next);
    }

    /**
     * 격리된 항목의 키를 커서 기준으로 한 페이지 본다. 진단용이며 claim은 이 목록을 읽지 않는다.
     * 커서 규칙은 {@link #listDead}와 같다(응답의 LastEvaluatedKey 기준). 원본 항목은 그대로 남아 있다.
     */
    public QuarantinedPage listQuarantined(String cursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(table)
                .indexName(dueIndex)
                .limit(limit);
        if (cursor == null) {
            request.keyConditionExpression("#gp = :q")
                    .expressionAttributeNames(Map.of("#gp", "gsi_pk"))
                    .expressionAttributeValues(Map.of(":q", s(QUARANTINE_PARTITION)));
        } else {
            request.keyConditionExpression("#gp = :q AND #gs > :cursor")
                    .expressionAttributeNames(Map.of("#gp", "gsi_pk", "#gs", "gsi_sk"))
                    .expressionAttributeValues(Map.of(":q", s(QUARANTINE_PARTITION), ":cursor", s(cursor)));
        }
        QueryResponse page = client.query(request.build());
        List<String> keys = new ArrayList<>();
        for (Map<String, AttributeValue> item : page.items()) {
            keys.add(itemKey(item));
        }
        String next = page.hasLastEvaluatedKey() ? str(page.lastEvaluatedKey(), "gsi_sk") : null;
        return new QuarantinedPage(keys, next);
    }

    /**
     * 격리된 건을 운영자가 명시적으로 되돌린다. 조건: 현재 격리 파티션이고, 일관된 읽기로 다시 읽은 항목이 역직렬화된다.
     * 되돌릴 때 색인 키(due 샤드·정렬 키)를 지금 값으로 다시 계산한다. PUBLISHED·DEAD는 되돌리지 않는다.
     * 조건이 맞지 않으면 false이고 아무 것도 바꾸지 않는다.
     */
    public boolean releaseQuarantined(String eventId) {
        Objects.requireNonNull(eventId, "eventId");
        Map<String, AttributeValue> fresh = readConsistent(
                Map.of(ATTR_PK, s(KEY_PREFIX + eventId), ATTR_SK, s(SK_META)));
        if (fresh == null || !QUARANTINE_PARTITION.equals(optionalStr(fresh, "gsi_pk"))) {
            return false;
        }
        OutboxRecord record;
        try {
            record = fromItem(fresh);
        } catch (RuntimeException stillBroken) {
            return false;
        }
        if (record.status() == OutboxStatus.PUBLISHED || record.status() == OutboxStatus.DEAD) {
            return false;
        }
        Guard guard = guardOf(fresh);
        Map<String, String> names = new HashMap<>(guard.names());
        names.put("#rgp", "gsi_pk");
        names.put("#rgs", "gsi_sk");
        names.put("#rdue", "due_at");
        Map<String, AttributeValue> values = new HashMap<>(guard.values());
        values.put(":rp", s(shardKey(eventId)));
        values.put(":rs", s(OutboxSortKey.of(record.dueAt(), eventId)));
        // 밀리초 없이 적힌 due_at은 임대 조건(밀리초 형식 비교)과 맞지 않아 영영 임대되지 않는다. 같은 형식으로 고쳐 쓴다.
        // 조건(guard)은 읽은 원래 due_at 값에 묶여 있으므로 그 사이의 변경은 쓰기를 막는다.
        values.put(":rd", s(TIME.format(record.dueAt())));
        return casUpdate(DynamoTransactions.update(table,
                keyOf(eventId),
                "SET #rgp = :rp, #rgs = :rs, #rdue = :rd",
                guard.condition(),
                names, values));
    }

    @Override
    public boolean requeueDead(String eventId, long expectedFence, Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MILLIS);
        Outcome outcome = runMark(DynamoTransactions.update(table,
                keyOf(eventId),
                "SET #st = :pend, #due = :at, #att = :zero, #fence = :newFence, #gp = :gp, #gs = :gs",
                "#st = :dead AND #fence = :expFence",
                Map.of("#st", "status", "#due", "due_at", "#att", "attempt", "#fence", "fence",
                        "#gp", "gsi_pk", "#gs", "gsi_sk"),
                Map.of(":pend", s(OutboxStatus.PENDING.name()), ":at", s(TIME.format(at)),
                        ":zero", n(0), ":newFence", n(expectedFence + 1),
                        ":gp", s(shardKey(eventId)), ":gs", s(OutboxSortKey.of(at, eventId)),
                        ":dead", s(OutboxStatus.DEAD.name()), ":expFence", n(expectedFence))));
        return outcome instanceof Committed;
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

    /** 읽은 스냅샷과 같을 때만 갱신한다. 조건 실패와 충돌은 "쓰지 않았다"는 뜻이므로 false로 건너뛴다. */
    private boolean casUpdate(TransactWriteItem item) {
        return transactions.execute(List.of(item), newToken()) instanceof Committed;
    }

    /** 발행 완료·실패 기록. 충돌은 같은 요청으로 재시도하고, 그래도 확정하지 못하면 예외로 끝낸다(거짓 결과 금지). */
    private Outcome runMark(TransactWriteItem item) {
        Outcome outcome = transactions.executeWithRetry(List.of(item), newToken());
        if (outcome instanceof Conflict) {
            throw new TransactionStoreException("outbox mark conflicted after retries; outcome not determined", null);
        }
        return outcome;
    }

    /** 발행 실패 기록에서 DEAD로 바꾼다. 마지막 오류 문구는 이 실패의 reason으로 고친다. */
    private TransactWriteItem deadOnFailureUpdate(String eventId, Instant at, String reason, long expectedFence) {
        return DynamoTransactions.update(table,
                keyOf(eventId),
                "SET #st = :dead, #err = :err, #due = :at, #gp = :gp, #gs = :gs",
                "#st = :expSt AND #fence = :expFence",
                Map.of("#st", "status", "#err", "last_error", "#due", "due_at", "#gp", "gsi_pk", "#gs", "gsi_sk",
                        "#fence", "fence"),
                Map.of(":dead", s(OutboxStatus.DEAD.name()), ":err", s(reason),
                        ":at", s(TIME.format(at)), ":gp", s(DEAD_PARTITION),
                        ":gs", s(OutboxSortKey.of(at, eventId)),
                        ":expSt", s(OutboxStatus.LEASED.name()), ":expFence", n(expectedFence)));
    }

    /** claim 경로의 DEAD 전환. 마지막 오류 문구는 건드리지 않는다(고정 문구로 덮지 않는다). */
    private TransactWriteItem deadOnClaimUpdate(OutboxRecord record, Instant at) {
        return DynamoTransactions.update(table,
                keyOf(record.event().eventId()),
                "SET #st = :dead, #due = :at, #gp = :gp, #gs = :gs",
                "#st = :expSt AND #fence = :expFence AND #due = :expDue",
                Map.of("#st", "status", "#due", "due_at", "#gp", "gsi_pk", "#gs", "gsi_sk", "#fence", "fence"),
                Map.of(":dead", s(OutboxStatus.DEAD.name()),
                        ":at", s(TIME.format(at)), ":gp", s(DEAD_PARTITION),
                        ":gs", s(OutboxSortKey.of(at, record.event().eventId())),
                        ":expSt", s(record.status().name()),
                        ":expFence", n(record.fence()),
                        ":expDue", s(TIME.format(record.dueAt()))));
    }

    /** claim 한 번 안의 격리 상태. 재읽기나 격리 쓰기가 한 번 실패하면 이 호출에서는 더 격리하지 않는다. */
    private static final class ClaimCall {
        boolean quarantineOpen = true;
    }

    /** 격리 쓰기의 조건(판정 근거 속성의 값 또는 부재)과 이름·값 치환. */
    private record Guard(Map<String, String> names, Map<String, AttributeValue> values, String condition) {
    }

    /**
     * 색인 투영이 깨져 보일 때의 처리. 일관된 읽기로 다시 읽고, 그때도 명백히 깨졌을 때만 격리한다.
     * 다시 읽은 항목이 정상이면 그 값을 돌려주어 정상 경로로 임대한다. 건너뛰면 null을 돌려준다.
     * 모르는 상태값은 버전 차이로 보고 격리하지 않는다. 건너뛰고 알린다.
     */
    private Map<String, AttributeValue> recheckBroken(Map<String, AttributeValue> projection, RuntimeException cause,
                                                      Instant now, ClaimCall call) {
        String key = itemKey(projection);
        if (!call.quarantineOpen || hasUnknownStatus(projection)) {
            notifySkipped(key, cause);
            return null;
        }
        Map<String, AttributeValue> fresh;
        try {
            fresh = readConsistent(projection);
        } catch (RuntimeException readFailure) {
            call.quarantineOpen = false;
            notifySkipped(key, cause);
            notifyQuarantineFailed(key, readFailure);
            return null;
        }
        if (fresh == null) {
            // 다시 읽으니 항목이 없다(삭제됐거나 키를 알 수 없다). 격리할 대상이 없다.
            notifySkipped(key, cause);
            return null;
        }
        try {
            fromItem(fresh);
            return fresh;
        } catch (RuntimeException stillBroken) {
            notifySkipped(key, stillBroken);
            if (!hasUnknownStatus(fresh)) {
                quarantine(fresh, now, call);
            }
            return null;
        }
    }

    /** 기본 키로 일관된 읽기를 한다. 없으면 null. */
    private Map<String, AttributeValue> readConsistent(Map<String, AttributeValue> item) {
        AttributeValue pk = item.get(ATTR_PK);
        AttributeValue sk = item.get(ATTR_SK);
        if (pk == null || sk == null) {
            return null;
        }
        GetItemResponse response = client.getItem(GetItemRequest.builder()
                .tableName(table)
                .key(Map.of(ATTR_PK, pk, ATTR_SK, sk))
                .consistentRead(true)
                .build());
        Map<String, AttributeValue> fresh = response == null ? null : response.item();
        return fresh == null || fresh.isEmpty() ? null : fresh;
    }

    /**
     * 다시 읽은 깨진 항목을 가져가기 색인에서 격리 파티션으로 옮긴다. 원본 속성은 그대로 둔다.
     * 조건은 다시 읽은 시점의 판정 근거 속성이 그대로일 때만이다. 그 사이에 운영자가 payload를 복구했거나
     * 다른 워커가 바꿨으면 쓰지 않는다. 쓰기 실패는 관측자에 알리고, 이 호출의 나머지 격리는 멈춘다.
     */
    private void quarantine(Map<String, AttributeValue> fresh, Instant now, ClaimCall call) {
        String key = itemKey(fresh);
        try {
            AttributeValue pk = fresh.get(ATTR_PK);
            AttributeValue sk = fresh.get(ATTR_SK);
            Guard guard = guardOf(fresh);
            Map<String, String> names = new HashMap<>(guard.names());
            names.put("#qgp", "gsi_pk");
            names.put("#qgs", "gsi_sk");
            Map<String, AttributeValue> values = new HashMap<>(guard.values());
            values.put(":qp", s(QUARANTINE_PARTITION));
            values.put(":qs", s(OutboxSortKey.of(now, pk.s().substring(KEY_PREFIX.length()))));
            casUpdate(DynamoTransactions.update(table,
                    Map.of(ATTR_PK, pk, ATTR_SK, sk),
                    "SET #qgp = :qp, #qgs = :qs",
                    guard.condition(),
                    names, values));
        } catch (RuntimeException failure) {
            call.quarantineOpen = false;
            notifyQuarantineFailed(key, failure);
        }
    }

    /** 판정 근거 속성으로 조건을 만든다. 읽은 값이 있으면 같을 때, 없었으면 없을 때만 참이다. */
    private static Guard guardOf(Map<String, AttributeValue> item) {
        Map<String, String> names = new HashMap<>();
        Map<String, AttributeValue> values = new HashMap<>();
        List<String> conditions = new ArrayList<>();
        names.put("#pk", ATTR_PK);
        conditions.add("attribute_exists(#pk)");
        for (int i = 0; i < JUDGED_ATTRS.size(); i++) {
            String attr = JUDGED_ATTRS.get(i);
            String name = "#j" + i;
            names.put(name, attr);
            AttributeValue read = item.get(attr);
            if (read == null) {
                conditions.add("attribute_not_exists(" + name + ")");
            } else if (EXISTENCE_ONLY.contains(attr)) {
                conditions.add("attribute_exists(" + name + ")");
            } else {
                String value = ":j" + i;
                values.put(value, read);
                conditions.add(name + " = " + value);
            }
        }
        return new Guard(names, values, String.join(" AND ", conditions));
    }

    /** 정의되지 않은 상태값인지. 버전 차이로 보고 격리하지 않는다. */
    private static boolean hasUnknownStatus(Map<String, AttributeValue> item) {
        AttributeValue status = item.get("status");
        if (status == null || status.s() == null) {
            return false;
        }
        for (OutboxStatus known : OutboxStatus.values()) {
            if (known.name().equals(status.s())) {
                return false;
            }
        }
        return true;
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
                        ":gs", s(OutboxSortKey.of(leaseUntil, record.event().eventId())),
                        ":expSt", s(record.status().name()),
                        ":expFence", n(record.fence()),
                        ":expDue", s(TIME.format(record.dueAt()))));
    }

    // ---- 내부: 관측자 호출 (예외는 삼킨다) ----------------------------------------------------

    private void notifySkipped(String key, RuntimeException cause) {
        try {
            observer.itemSkipped(key, cause);
        } catch (RuntimeException ignoredByContract) {
            // 관측자 예외는 claim 결과를 바꾸지 않는다(Javadoc 계약).
        }
    }

    private void notifyStopped(RuntimeException cause, int claimedSoFar) {
        try {
            observer.claimStopped(cause, claimedSoFar);
        } catch (RuntimeException ignoredByContract) {
            // 관측자 예외는 claim 결과를 바꾸지 않는다(Javadoc 계약).
        }
    }

    private void notifyQuarantineFailed(String key, RuntimeException cause) {
        try {
            observer.quarantineFailed(key, cause);
        } catch (RuntimeException ignoredByContract) {
            // 관측자 예외는 claim 결과를 바꾸지 않는다(Javadoc 계약).
        }
    }

    private void notifyPageLimitReached(int pagesRead, int claimedSoFar) {
        try {
            observer.pageLimitReached(pagesRead, claimedSoFar);
        } catch (RuntimeException ignoredByContract) {
            // 관측자 예외는 claim 결과를 바꾸지 않는다(Javadoc 계약).
        }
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
            item.put("gsi_sk", s(OutboxSortKey.of(dueAt, event.eventId())));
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

    /**
     * 항목을 모델로 바꾼다. 명백한 손상(필수 속성 부재, 형식 불가, due 색인 상태인데 due_at 없음)은 예외로 알린다.
     * 모르는 상태값은 여기서 예외가 나지만, 격리 대상이 아니다({@link #hasUnknownStatus}로 따로 거른다).
     */
    private OutboxRecord fromItem(Map<String, AttributeValue> item) {
        OutboxEvent event = new OutboxEvent(
                str(item, "event_id"),
                str(item, "event_type"),
                str(item, "partition_key"),
                str(item, "payload"),
                Instant.parse(str(item, "created_at")));
        OutboxStatus status = OutboxStatus.valueOf(str(item, "status"));
        Instant dueAt = optionalInstant(item, "due_at");
        if (dueAt == null && (status == OutboxStatus.PENDING || status == OutboxStatus.RETRY_WAIT
                || status == OutboxStatus.LEASED)) {
            throw new TransactionStoreException("corrupt outbox item: missing due_at for a due-index state", null);
        }
        return new OutboxRecord(
                event,
                status,
                Integer.parseInt(num(item, "attempt")),
                Long.parseLong(num(item, "fence")),
                dueAt,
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

    private static String itemKey(Map<String, AttributeValue> item) {
        AttributeValue pk = item.get(ATTR_PK);
        return pk == null || pk.s() == null ? "<pk 없음>" : pk.s();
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
