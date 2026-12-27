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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 실행 기록, 적재 전 목록, 체크포인트, 실행 잠금을 한 테이블에 저장한다(G-2). 이관 대상 두 테이블과 같은 테이블은 거절한다.
 *
 * <p>항목 구성(pk, sk):
 * <ul>
 *   <li>{@code CHECKPOINT / CURSOR}: 체크포인트. 저장할 때마다 {@code ver}가 1 오르고, 읽은 {@code ver}가 그대로일 때만 쓴다.</li>
 *   <li>{@code LOCK / RUN}: 실행 잠금. 소유자 실행 id가 들어간다. 자동 만료는 없다. 정상 종료나 실행 중 예외에서만 풀린다.
 *       프로세스가 죽어 남은 잠금은 {@link #releaseRunLock}을 명시적으로 불러야 풀린다.</li>
 *   <li>{@code RUN#id / RECORD}: 실행 기록(첫 실행 여부, 목록 조각 수, 사본 수, 종료, 끝 도달, 되돌림 표시, 결과 건수).</li>
 *   <li>{@code RUN#id / LIST#nnnnnn}: 적재 전 목록 조각. 조각마다 {@code chunkSize}개 이하의 사본 행을 담는다(400KB 한도 안).</li>
 * </ul>
 *
 * <p>저장하는 값은 계정 번호와 다섯 값뿐이다. 이메일, 해시, 로그인 ID, 외부 식별자는 쓰지 않는다. 예외 메시지도 종류만 담는다.
 * 모든 쓰기는 {@code writeId}를 붙인다. 응답이 유실되면 강한 일관성 읽기로 {@code writeId}를 확인하고, 없으면 멈춘다(다시 쓰지 않는다).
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
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.table = java.util.Objects.requireNonNull(table, "table");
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
    public void beginRun(String runId, boolean firstRun, List<MigratedItem> preloadCopies) {
        acquireLock(runId);
        try {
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
            record.put("chunks", n(chunks.size()));
            record.put("copies", n(preloadCopies.size()));
            record.put("rolledBack", AttributeValue.builder().bool(false).build());
            record.put("reachedEnd", AttributeValue.builder().bool(false).build());
            PutItemRequest request = PutItemRequest.builder().tableName(table).item(record)
                    .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK)).build();
            putOnce(request, writeId, RUN_PREFIX + runId, RECORD_SK, "실행 기록이 이미 있다. 거절한다");
        } catch (RuntimeException e) {
            releaseRunLockQuietly(runId, e);
            throw e;
        }
    }

    @Override
    public void endRun(String runId, Map<String, Long> runCounts) {
        client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(RUN_PREFIX + runId, RECORD_SK))
                .updateExpression("SET endedCounts = :counts")
                .conditionExpression("attribute_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK))
                .expressionAttributeValues(Map.of(":counts", countsAttribute(runCounts))).build());
        releaseRunLock(runId);
    }

    @Override
    public void releaseRunLock(String runId) {
        try {
            client.deleteItem(DeleteItemRequest.builder().tableName(table).key(key(LOCK_PK, LOCK_SK))
                    .conditionExpression("#owner = :runId").expressionAttributeNames(Map.of("#owner", "owner"))
                    .expressionAttributeValues(Map.of(":runId", s(runId))).build());
        } catch (ConditionalCheckFailedException notOwner) {
            // 이 실행의 잠금이 아니다. 아무것도 풀지 않는다.
        }
    }

    @Override
    public Optional<List<MigratedItem>> firstRunPreload(List<String> runIds) {
        List<String> firsts = new ArrayList<>();
        for (String id : runIds) {
            Map<String, AttributeValue> record = get(RUN_PREFIX + id, RECORD_SK);
            if (!record.isEmpty() && bool(record, "firstRun") && !bool(record, "rolledBack")) {
                firsts.add(id);
            }
        }
        if (firsts.size() != 1) {
            return Optional.empty();
        }
        String id = firsts.get(0);
        Map<String, AttributeValue> record = get(RUN_PREFIX + id, RECORD_SK);
        List<Map<String, AttributeValue>> chunks = new ArrayList<>();
        Map<String, AttributeValue> values = Map.of(":pk", s(RUN_PREFIX + id), ":prefix", s(LIST_PREFIX));
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder query = QueryRequest.builder().tableName(table).consistentRead(true)
                    .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                    .expressionAttributeNames(Map.of("#pk", PK, "#sk", SK)).expressionAttributeValues(values);
            if (startKey != null) {
                query.exclusiveStartKey(startKey);
            }
            var page = client.query(query.build());
            page.items().forEach(chunks::add);
            startKey = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        chunks.sort(Comparator.comparing(c -> string(c, SK)));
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

    @Override
    public void markRolledBack(List<String> runIds) {
        for (String id : runIds) {
            client.updateItem(UpdateItemRequest.builder().tableName(table).key(key(RUN_PREFIX + id, RECORD_SK))
                    .updateExpression("SET rolledBack = :t").conditionExpression("attribute_exists(#pk)")
                    .expressionAttributeNames(Map.of("#pk", PK))
                    .expressionAttributeValues(Map.of(":t", AttributeValue.builder().bool(true).build())).build());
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

    /** 잠금을 잡는다. 이미 다른 실행이 잡고 있으면 대상 쓰기 전에 멈춘다. */
    private void acquireLock(String runId) {
        String writeId = UUID.randomUUID().toString();
        Map<String, AttributeValue> lock = new HashMap<>(key(LOCK_PK, LOCK_SK));
        lock.put("owner", s(runId));
        lock.put(WRITE_ID, s(writeId));
        PutItemRequest request = PutItemRequest.builder().tableName(table).item(lock)
                .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Map.of("#pk", PK)).build();
        putOnce(request, writeId, LOCK_PK, LOCK_SK, "다른 실행이 잠금을 잡고 있다. 대상 쓰기 전에 멈춘다");
    }

    private void releaseRunLockQuietly(String runId, RuntimeException failure) {
        try {
            releaseRunLock(runId);
        } catch (RuntimeException suppressed) {
            failure.addSuppressed(suppressed);
        }
    }

    /**
     * 쓰기를 한 번 보낸다. 조건 실패는 {@code conflict} 메시지의 예외다. 응답이 유실되면 강한 일관성으로 읽어
     * {@code writeId}가 있으면 저장된 것이고, 없으면 저장되지 않은 것이다. 어느 쪽이든 다시 쓰지 않는다.
     */
    private void putOnce(PutItemRequest request, String writeId, String pk, String sk, String conflict) {
        try {
            client.putItem(request);
        } catch (ConditionalCheckFailedException e) {
            throw new IllegalStateException(conflict, e);
        } catch (SdkException e) {
            Map<String, AttributeValue> now = get(pk, sk);
            if (writeId.equals(stringOrNull(now, WRITE_ID))) {
                return;
            }
            throw new IllegalStateException("저장 응답이 유실됐고 저장되지 않았다. 다시 쓰지 않는다", e);
        }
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
        counts.forEach((k, v) -> out.put(k, n(v)));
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
