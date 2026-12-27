package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Checkpoint;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 실행 기록, 적재 전 목록, 체크포인트, 실행 잠금, 실행 id 색인을 한 테이블에 저장한다(G-2). 이관 대상 두 테이블과 같은 이름은 거절한다.
 *
 * <p>항목 구성(pk, sk):
 * <ul>
 *   <li>{@code CHECKPOINT / CURSOR}: 체크포인트. 저장마다 {@code ver}가 1 오르고, 읽은 {@code ver}일 때만 쓴다.</li>
 *   <li>{@code LOCK / RUN}: 실행 잠금(소유자). 자동 만료가 없다. 정상 종료, 실행 중 예외, 되돌리기 종료에서 풀린다.
 *       죽은 프로세스의 잠금은 운영자가 {@link #releaseRunLock}으로 명시 해제한다.</li>
 *   <li>{@code RUN#id / RECORD}: 실행 기록(첫 실행 여부, 첫 실행 id, 시작·종료 시각, 목록 조각 수, 사본 수, 결과 건수,
 *       되돌림 집합·시각·결과 건수).</li>
 *   <li>{@code RUN#id / LIST#nnnnnn}: 적재 전 목록 조각. 조각당 {@code chunkSize}건 이하.</li>
 *   <li>{@code INDEX / RUNS}: 실행 id 집합(string set). {@code ADD}로 갱신하므로 동시에 써도 id를 잃지 않는다.</li>
 * </ul>
 *
 * <p>저장하는 값은 계정 번호와 다섯 값뿐이다. 이메일, 해시, 로그인 ID, 외부 식별자는 쓰지 않는다. 예외 메시지에는 종류만 담는다.
 * 모든 쓰기는 {@code writeId}를 붙인다. 조건 실패나 응답 유실이 와도 {@code writeId}를 강한 일관성으로 읽어 자기 쓰기면 진행하고,
 * 아니면 멈춘다. 같은 내용을 다시 쓰지 않는다.
 */
public final class DynamoRunStore implements RunStore {

    static final int DEFAULT_CHUNK_SIZE = 100;
    private static final String PK = "pk";
    private static final String SK = "sk";
    private static final String WRITE_ID = "writeId";
    private static final String CHECKPOINT_PK = "CHECKPOINT";
    private static final String CHECKPOINT_SK = "CURSOR";
    private static final String LOCK_PK = "LOCK";
    private static final String LOCK_SK = "RUN";
    private static final String INDEX_PK = "INDEX";
    private static final String INDEX_SK = "RUNS";
    private static final String RUN_PREFIX = "RUN#";
    private static final String RECORD_SK = "RECORD";
    private static final String LIST_PREFIX = "LIST#";
    private static final List<String> COPY_VALUES = List.of("version", "accountStatus", "devAiAccess",
            "revokedAfter", "mcpRevokedAfter");

    private final DynamoDbClient client;
    private final String table;
    private final int chunkSize;
    /** 마지막으로 읽었거나 쓴 체크포인트 버전. 0이면 항목이 없다. 저장은 이 값을 조건으로 쓴다. */
    private long loadedVersion;

    public DynamoRunStore(DynamoDbClient client, String table, String identityTable, String statusTable) {
        this(client, table, identityTable, statusTable, DEFAULT_CHUNK_SIZE);
    }

    DynamoRunStore(DynamoDbClient client, String table, String identityTable, String statusTable, int chunkSize) {
        this.client = Objects.requireNonNull(client, "client");
        this.table = Objects.requireNonNull(table, "table");
        if (table.isBlank()) {
            throw new IllegalArgumentException("실행 기록 테이블 이름이 비었다");
        }
        if (table.equals(identityTable) || table.equals(statusTable)) {
            throw new IllegalArgumentException("실행 기록 테이블이 이관 대상 테이블과 같다. 거절한다");
        }
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        this.chunkSize = chunkSize;
    }

    /** 마지막 load()가 읽은 체크포인트 버전(없으면 0). 같은 내용으로 다시 저장돼도 버전은 오른다. */
    public long loadedVersion() {
        return loadedVersion;
    }

    @Override
    public Optional<Checkpoint> load() {
        Map<String, AttributeValue> item = get(CHECKPOINT_PK, CHECKPOINT_SK);
        if (item.isEmpty()) {
            loadedVersion = 0L;
            return Optional.empty();
        }
        loadedVersion = number(item, "ver");
        return Optional.of(new Checkpoint(string(item, "lastAccountId"), number(item, "processed"),
                string(item, "toolVersion"), counts(item), stringOrNull(item, "sourceId"),
                stringOrNull(item, "targetId"), runIds(item)));
    }

    @Override
    public void save(Checkpoint checkpoint) {
        long next = loadedVersion + 1L;
        String writeId = UUID.randomUUID().toString();
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(PK, s(CHECKPOINT_PK));
        item.put(SK, s(CHECKPOINT_SK));
        item.put("ver", n(next));
        item.put(WRITE_ID, s(writeId));
        item.put("lastAccountId", s(checkpoint.lastAccountId()));
        item.put("processed", n(checkpoint.processed()));
        item.put("toolVersion", s(checkpoint.toolVersion()));
        item.put("counts", countsAttribute(checkpoint.counts()));
        if (checkpoint.sourceId() != null) {
            item.put("sourceId", s(checkpoint.sourceId()));
        }
        if (checkpoint.targetId() != null) {
            item.put("targetId", s(checkpoint.targetId()));
        }
        if (checkpoint.runIds() != null) {
            item.put("runIds", AttributeValue.builder().l(checkpoint.runIds().stream().map(DynamoRunStore::s).toList()).build());
        }
        PutItemRequest.Builder request = PutItemRequest.builder().tableName(table).item(item);
        if (loadedVersion == 0L) {
            request.conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK));
        } else {
            request.conditionExpression("#ver = :expected").expressionAttributeNames(Map.of("#ver", "ver"))
                    .expressionAttributeValues(Map.of(":expected", n(loadedVersion)));
        }
        putOnce(request.build(), writeId, CHECKPOINT_PK, CHECKPOINT_SK,
                "체크포인트가 읽은 뒤 바뀌었다. 저장을 거절한다");
        loadedVersion = next;
    }

    @Override
    public void clear() {
        client.deleteItem(DeleteItemRequest.builder().tableName(table).key(key(CHECKPOINT_PK, CHECKPOINT_SK)).build());
        loadedVersion = 0L;
    }

    @Override
    public void acquireRunLock(String owner) {
        String writeId = UUID.randomUUID().toString();
        Map<String, AttributeValue> lock = new HashMap<>(key(LOCK_PK, LOCK_SK));
        lock.put("owner", s(owner));
        lock.put("kind", s(owner.startsWith("rollback-") ? "ROLLBACK" : "TRANSFER"));
        lock.put("acquiredAt", s(java.time.Instant.now().toString()));
        lock.put(WRITE_ID, s(writeId));
        PutItemRequest request = PutItemRequest.builder().tableName(table).item(lock)
                .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK)).build();
        putOnce(request, writeId, LOCK_PK, LOCK_SK, "다른 실행이나 되돌리기가 잠금을 잡고 있다. 대상 쓰기 전에 멈춘다");
    }

    @Override
    public LockInfo lockHolder() {
        Map<String, AttributeValue> lock = get(LOCK_PK, LOCK_SK);
        if (lock.isEmpty()) {
            return null;
        }
        return new LockInfo(stringOrNull(lock, "owner"), stringOrNull(lock, "kind"), stringOrNull(lock, "acquiredAt"));
    }

    @Override
    public void releaseRunLock(String owner) {
        try {
            client.deleteItem(DeleteItemRequest.builder().tableName(table).key(key(LOCK_PK, LOCK_SK))
                    .conditionExpression("#owner = :owner").expressionAttributeNames(Map.of("#owner", "owner"))
                    .expressionAttributeValues(Map.of(":owner", s(owner))).build());
        } catch (ConditionalCheckFailedException notOwner) {
            // 이 소유자의 잠금이 아니다. 아무것도 풀지 않는다.
        }
    }

    @Override
    public void beginRun(String runId, boolean firstRun, String firstRunId, List<MigratedItem> preloadCopies) {
        List<List<MigratedItem>> chunks = partition(preloadCopies, chunkSize);
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, AttributeValue> chunk = new HashMap<>(key(RUN_PREFIX + runId, LIST_PREFIX + pad(i)));
            chunk.put("copies", AttributeValue.builder().l(chunks.get(i).stream().map(DynamoRunStore::copyAttribute).toList()).build());
            client.putItem(PutItemRequest.builder().tableName(table).item(chunk).build());
        }
        String writeId = UUID.randomUUID().toString();
        Map<String, AttributeValue> record = new HashMap<>(key(RUN_PREFIX + runId, RECORD_SK));
        record.put(WRITE_ID, s(writeId));
        record.put("firstRun", AttributeValue.builder().bool(firstRun).build());
        record.put("firstRunId", s(firstRunId));
        record.put("startedAt", n(System.currentTimeMillis()));
        record.put("chunks", n(chunks.size()));
        record.put("copies", n(preloadCopies.size()));
        record.put("reachedEnd", AttributeValue.builder().bool(false).build());
        PutItemRequest request = PutItemRequest.builder().tableName(table).item(record)
                .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK)).build();
        putOnce(request, writeId, RUN_PREFIX + runId, RECORD_SK, "실행 기록이 이미 있다. 거절한다");
        addToIndex(runId);
    }

    @Override
    public void endRun(String runId, Map<String, Long> runCounts) {
        client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(RUN_PREFIX + runId, RECORD_SK))
                .updateExpression("SET endedCounts = :counts, endedAt = :at")
                .conditionExpression("attribute_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK))
                .expressionAttributeValues(Map.of(":counts", countsAttribute(runCounts), ":at", n(System.currentTimeMillis())))
                .build());
        releaseRunLock(runId);
    }

    @Override
    public RunInfo runInfo(String runId) {
        Map<String, AttributeValue> record = get(RUN_PREFIX + runId, RECORD_SK);
        if (record.isEmpty()) {
            return null;
        }
        Optional<List<MigratedItem>> list = loadList(runId, record);
        String firstId = stringOrNull(record, "firstRunId");
        return new RunInfo(bool(record, "firstRun"), firstId == null ? runId : firstId,
                list.orElse(List.of()), list.isPresent(), stringOrNull(record, "rollbackGroup"));
    }

    @Override
    public List<String> indexedRunIds() {
        Map<String, AttributeValue> index = get(INDEX_PK, INDEX_SK);
        AttributeValue ids = index.get("runIds");
        return ids == null ? List.of() : List.copyOf(ids.ss());
    }

    @Override
    public void markRolledBack(List<String> runIds, Map<String, Long> rollbackCounts) {
        if (runIds.stream().anyMatch(id -> id == null || id.contains(","))) {
            // 집합은 쉼표로 이어 저장하므로 쉼표가 든 id는 저장하지 않는다(NOTE j).
            throw new IllegalArgumentException("실행 id에 쉼표가 있어 되돌림 집합을 저장하지 않는다");
        }
        String group = String.join(",", runIds.stream().sorted().toList());
        long now = System.currentTimeMillis();
        for (String id : runIds) {
            client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(RUN_PREFIX + id, RECORD_SK))
                    .updateExpression("SET rollbackGroup = :group, rolledAt = :at, rollbackCounts = :counts")
                    .conditionExpression("attribute_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK))
                    .expressionAttributeValues(Map.of(":group", s(group), ":at", n(now),
                            ":counts", countsAttribute(rollbackCounts)))
                    .build());
        }
    }

    @Override
    public void markReachedEnd(String runId) {
        client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(RUN_PREFIX + runId, RECORD_SK))
                .updateExpression("SET reachedEnd = :t").conditionExpression("attribute_exists(#pk)")
                .expressionAttributeNames(Map.of("#pk", PK))
                .expressionAttributeValues(Map.of(":t", AttributeValue.builder().bool(true).build())).build());
    }

    @Override
    public boolean reachedEnd(String runId) {
        Map<String, AttributeValue> record = get(RUN_PREFIX + runId, RECORD_SK);
        return !record.isEmpty() && bool(record, "reachedEnd");
    }

    /** 색인에 id를 더한다. 응답이 유실되면 강한 일관성으로 확인하고, 없으면 실패로 멈춘다. 같은 값을 두 번 더해도 같다. */
    private void addToIndex(String runId) {
        try {
            client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(INDEX_PK, INDEX_SK))
                    .updateExpression("ADD runIds :id").expressionAttributeValues(Map.of(":id", AttributeValue.builder().ss(runId).build()))
                    .build());
        } catch (SdkException e) {
            if (!indexedRunIds().contains(runId)) {
                throw new IllegalStateException("실행 색인 저장 응답이 유실됐고 저장되지 않았다. 다시 쓰지 않는다", e);
            }
        }
    }

    /** 쓰기를 한 번 보낸다. 조건 실패 또는 응답 유실에서도 {@code writeId}가 자기 것이면 저장된 것으로 본다(SDK 자동 재시도 포함). */
    private void putOnce(PutItemRequest request, String writeId, String pk, String sk, String conflict) {
        try {
            client.putItem(request);
        } catch (ConditionalCheckFailedException e) {
            if (writeId.equals(stringOrNull(get(pk, sk), WRITE_ID))) {
                return;
            }
            throw new IllegalStateException(conflict, e);
        } catch (SdkException e) {
            if (writeId.equals(stringOrNull(get(pk, sk), WRITE_ID))) {
                return;
            }
            throw new IllegalStateException("저장 응답이 유실됐고 저장되지 않았다. 다시 쓰지 않는다", e);
        }
    }

    /** 실행의 목록 조각을 모두 읽어 조각 수와 사본 수가 기록과 맞을 때만 돌려준다. 맞지 않으면 empty다. */
    private Optional<List<MigratedItem>> loadList(String runId, Map<String, AttributeValue> record) {
        List<Map<String, AttributeValue>> chunks = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder query = QueryRequest.builder().tableName(table).consistentRead(true)
                    .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                    .expressionAttributeNames(Map.of("#pk", PK, "#sk", SK))
                    .expressionAttributeValues(Map.of(":pk", s(RUN_PREFIX + runId), ":prefix", s(LIST_PREFIX)));
            if (startKey != null) {
                query.exclusiveStartKey(startKey);
            }
            var page = client.query(query.build());
            chunks.addAll(page.items());
            startKey = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        chunks.sort((a, b) -> string(a, SK).compareTo(string(b, SK)));
        if (chunks.size() != number(record, "chunks")) {
            return Optional.empty();
        }
        List<MigratedItem> copies = new ArrayList<>();
        for (Map<String, AttributeValue> chunk : chunks) {
            for (AttributeValue copy : chunk.get("copies").l()) {
                copies.add(fromCopyAttribute(copy));
            }
        }
        if (copies.size() != number(record, "copies")) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(copies));
    }

    /**
     * 대상 전용 계정 목록(계약 3.18). 실행 기록 표 안의 RUN#TARGET_ONLY 파티션에 둔다. 실행 ID는 UUID라 실행 기록 파티션과 겹치지 않는다.
     * 조각 키에 저장 식별자(writeId)를 넣고 머리에 그 값을 적는다. 읽을 때는 머리의 writeId 조각만 읽는다.
     */
    private static final String TONLY_PK = "RUN#TARGET_ONLY";
    private static final String TONLY_HEAD_SK = "HEAD";
    private static final String TONLY_LIST_PREFIX = "LIST#";

    /** 대상 전용 계정 목록: 계정 번호와 요약값뿐이다(회원 값은 없다). */
    public record TargetOnlyList(String targetId, Map<String, String> digests) {
        public TargetOnlyList {
            digests = Map.copyOf(digests);
        }
    }

    /**
     * 대상 전용 계정 목록을 쓴다. 조각을 먼저 쓰고 머리 항목을 마지막에 한 번 쓴다. 머리가 이미 있으면 덮어쓰지 않고 실패한다.
     * 앞 시도가 남긴 조각은 다른 writeId라서 읽히지 않는다(다음 저장을 막지 않는다).
     */
    public void saveTargetOnlyList(String targetId, Map<String, String> digests) {
        if (!get(TONLY_PK, TONLY_HEAD_SK).isEmpty()) {
            throw new IllegalStateException("대상 전용 계정 목록이 이미 있다. 덮어쓰지 않는다");
        }
        String writeId = UUID.randomUUID().toString();
        List<Map.Entry<String, String>> entries = new ArrayList<>(new TreeMap<>(digests).entrySet());
        List<List<Map.Entry<String, String>>> chunks = partition(entries, chunkSize);
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, AttributeValue> chunk = new HashMap<>(key(TONLY_PK, TONLY_LIST_PREFIX + writeId + "#" + pad(i)));
            chunk.put("entries", AttributeValue.builder().l(chunks.get(i).stream()
                    .map(e -> s(e.getKey() + "|" + e.getValue())).toList()).build());
            client.putItem(PutItemRequest.builder().tableName(table).item(chunk).build());
        }
        Map<String, AttributeValue> head = new HashMap<>(key(TONLY_PK, TONLY_HEAD_SK));
        head.put("targetId", s(targetId));
        head.put("count", n(entries.size()));
        head.put("chunks", n(chunks.size()));
        head.put(WRITE_ID, s(writeId));
        try {
            client.putItem(PutItemRequest.builder().tableName(table).item(head)
                    .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK)).build());
        } catch (ConditionalCheckFailedException exists) {
            throw new IllegalStateException("대상 전용 계정 목록이 이미 있다. 덮어쓰지 않는다", exists);
        }
    }

    /**
     * 대상 전용 계정 목록을 읽는다. 머리의 writeId 조각만 센다. 머리가 없거나, 조각 수·건수가 머리와 다르거나, 형식이 틀리거나,
     * 계정 번호가 중복되거나, 표식 요약값(RUN_MARKED)이 들어 있으면 empty다. empty는 "목록이 없다"로 다룬다(재비교는 실패한다).
     */
    public Optional<TargetOnlyList> loadTargetOnlyList() {
        Map<String, AttributeValue> head = get(TONLY_PK, TONLY_HEAD_SK);
        if (head.isEmpty()) {
            return Optional.empty();
        }
        String writeId = stringOrNull(head, WRITE_ID);
        if (writeId == null) {
            return Optional.empty();
        }
        String prefix = TONLY_LIST_PREFIX + writeId + "#";
        List<Map<String, AttributeValue>> chunks = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder query = QueryRequest.builder().tableName(table).consistentRead(true)
                    .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                    .expressionAttributeNames(Map.of("#pk", PK, "#sk", SK))
                    .expressionAttributeValues(Map.of(":pk", s(TONLY_PK), ":prefix", s(prefix)));
            if (startKey != null) {
                query.exclusiveStartKey(startKey);
            }
            var page = client.query(query.build());
            chunks.addAll(page.items());
            startKey = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        chunks.sort((a, b) -> string(a, SK).compareTo(string(b, SK)));
        if (chunks.size() != number(head, "chunks")) {
            return Optional.empty();
        }
        Map<String, String> digests = new TreeMap<>();
        long seen = 0L;
        for (Map<String, AttributeValue> chunk : chunks) {
            AttributeValue list = chunk.get("entries");
            if (list == null || !list.hasL()) {
                return Optional.empty();
            }
            for (AttributeValue entry : list.l()) {
                String text = entry.s();
                int bar = text == null ? -1 : text.indexOf('|');
                if (bar <= 0 || bar == text.length() - 1) {
                    return Optional.empty();
                }
                String digest = text.substring(bar + 1);
                if (IdentityFullRecheck.RUN_MARKED_DIGEST.equals(digest)) {
                    return Optional.empty();
                }
                if (digests.putIfAbsent(text.substring(0, bar), digest) != null) {
                    return Optional.empty();
                }
                seen++;
            }
        }
        if (seen != number(head, "count") || digests.size() != seen) {
            return Optional.empty();
        }
        return Optional.of(new TargetOnlyList(string(head, "targetId"), digests));
    }

    private Map<String, AttributeValue> get(String pk, String sk) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder().tableName(table)
                .key(key(pk, sk)).consistentRead(true).build()).item();
        return item == null ? Map.of() : item;
    }

    private static Map<String, AttributeValue> key(String pk, String sk) {
        Map<String, AttributeValue> key = new HashMap<>();
        key.put(PK, s(pk));
        key.put(SK, s(sk));
        return key;
    }

    private static AttributeValue copyAttribute(MigratedItem copy) {
        Map<String, AttributeValue> attrs = new LinkedHashMap<>();
        attrs.put("accountId", s(copy.pk()));
        for (String name : COPY_VALUES) {
            Object value = copy.attribute(name);
            if (value == null) {
                continue;
            }
            if (value instanceof Long l) {
                attrs.put(name, n(l));
            } else if (value instanceof String str) {
                attrs.put(name, s(str));
            } else {
                throw new IllegalArgumentException("지원하지 않는 사본 값 종류다");
            }
        }
        return AttributeValue.builder().m(attrs).build();
    }

    private static MigratedItem fromCopyAttribute(AttributeValue copy) {
        Map<String, AttributeValue> attrs = copy.m();
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, AttributeValue> e : attrs.entrySet()) {
            if (e.getKey().equals("accountId")) {
                continue;
            }
            values.put(e.getKey(), e.getValue().n() != null ? (Object) Long.parseLong(e.getValue().n()) : e.getValue().s());
        }
        return new MigratedItem(Table.ACCOUNT_STATUS, attrs.get("accountId").s(), null, values);
    }

    private static AttributeValue countsAttribute(Map<String, Long> counts) {
        Map<String, AttributeValue> out = new LinkedHashMap<>();
        new TreeMap<>(counts).forEach((k, v) -> out.put(k, n(v)));
        return AttributeValue.builder().m(out).build();
    }

    private static Map<String, Long> counts(Map<String, AttributeValue> item) {
        Map<String, Long> out = new HashMap<>();
        item.get("counts").m().forEach((k, v) -> out.put(k, Long.parseLong(v.n())));
        return out;
    }

    private static List<String> runIds(Map<String, AttributeValue> item) {
        AttributeValue ids = item.get("runIds");
        return ids == null ? null : ids.l().stream().map(AttributeValue::s).toList();
    }

    private static <T> List<List<T>> partition(List<T> items, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) {
            out.add(List.copyOf(items.subList(i, Math.min(items.size(), i + size))));
        }
        return out;
    }

    private static String pad(int index) {
        return String.format("%06d", index);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static String string(Map<String, AttributeValue> item, String name) {
        return item.get(name).s();
    }

    private static String stringOrNull(Map<String, AttributeValue> item, String name) {
        AttributeValue v = item.get(name);
        return v == null ? null : v.s();
    }

    private static long number(Map<String, AttributeValue> item, String name) {
        return Long.parseLong(item.get(name).n());
    }

    private static boolean bool(Map<String, AttributeValue> item, String name) {
        AttributeValue v = item.get(name);
        return v != null && Boolean.TRUE.equals(v.bool());
    }
}
