package com.ranikunlabs.platform.identity.migration;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Checkpoint;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.TransferTestFixtures.MemorySource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실행 기록 저장소(DynamoRunStore)를 DynamoDB Local에서 시험한다. 이관 대상 두 테이블과 실행 기록 테이블은 서로 다르다.
 * 각 시험은 새 테이블 세 개를 쓴다.
 */
class DynamoRunStoreTest {

    private static final String VERSION = "identity-transfer-runner/1";
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-disableTelemetry", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + port))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    private record Tables(String identity, String status, String run) {
    }

    private static Tables freshTables() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        Tables t = new Tables("identity-rs-" + suffix, "account-status-rs-" + suffix, "run-store-rs-" + suffix);
        client.createTable(CreateTableRequest.builder().tableName(t.identity())
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(t.status())
                .attributeDefinitions(attr("accountId"))
                .keySchema(key("accountId", KeyType.HASH))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(t.run())
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        return t;
    }

    private static AttributeDefinition attr(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static DynamoRunStore store(Tables t) {
        return new DynamoRunStore(client, t.run(), t.identity(), t.status());
    }

    private static DynamoTransferTestTarget target(Tables t) {
        return new DynamoTransferTestTarget(client, t.identity(), t.status());
    }

    private static IdentityTransferRunner runner(MemorySource source, DynamoTransferTestTarget target, RunStore store) {
        return new IdentityTransferRunner(TransferTestFixtures.KEYER, source, target, store);
    }

    private static Options write() {
        return Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of());
    }

    private static IdentityTransferRunner.PreloadCheck firstRunCheck(List<MigratedItem> copies) {
        return new IdentityTransferRunner.PreloadCheck(new IdentityTransferRunner.PreloadCheckReport(
                false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
    }

    /** 되돌리기 판정이 준 첫 실행 목록. 판정이 거절하면 빈 목록이다(거절은 되돌리기 자체가 사유를 낸다). */
    private static List<MigratedItem> copiesOf(RunStore store, List<String> ids) {
        RunStore.FirstRunLookup lookup = store.lookupFirstRun(ids);
        return lookup.refusal() == null ? lookup.copies() : List.of();
    }

    private static IdentityTransferRunner.WholeRollbackReport rollbackAll(RunStore store, DynamoTransferTestTarget target,
                                                                          Snapshot source, List<String> ids) {
        return runner(new MemorySource(source), target, store).rollbackAllRuns(ids, firstRunCheck(copiesOf(store, ids)),
                new MemorySource(source), 100, true, false);
    }

    private static MigratedItem copy(String accountId, long version) {
        return new MigratedItem(Table.ACCOUNT_STATUS, accountId, null,
                Map.of("version", version, "accountStatus", "ACTIVE"));
    }

    private static String str(Map<String, AttributeValue> item, String name) {
        AttributeValue v = item == null ? null : item.get(name);
        return v == null ? null : v.s();
    }

    private static Object invokeReal(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(client, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /**
     * 실제 클라이언트 앞에 끼는 실패 주입기. 지정한 작업과 요청에서 던진다.
     * {@code performFirst}가 참이면 실제로 쓴 뒤 던진다(응답 유실 또는 SDK 자동 재시도 뒤의 조건 실패를 흉내 낸다).
     */
    private static DynamoDbClient faulty(String operation, Predicate<Object> which, Supplier<RuntimeException> thrown,
                                         boolean performFirst, AtomicInteger hits) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoRunStoreTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals(operation) && args != null && args.length == 1 && which.test(args[0])) {
                        hits.incrementAndGet();
                        if (performFirst) {
                            invokeReal(method, args);
                        }
                        throw thrown.get();
                    }
                    return invokeReal(method, args);
                });
    }

    private static Predicate<Object> putRecord() {
        return r -> r instanceof PutItemRequest p && "RECORD".equals(str(p.item(), "sk"));
    }

    private static Predicate<Object> putChunk(String index) {
        return r -> r instanceof PutItemRequest p && ("LIST#" + index).equals(str(p.item(), "sk"));
    }

    private static Predicate<Object> updateIndex() {
        return r -> r instanceof UpdateItemRequest u && "INDEX".equals(str(u.key(), "pk"));
    }

    private static Predicate<Object> deleteCheckpoint() {
        return r -> r instanceof DeleteItemRequest d && "CHECKPOINT".equals(str(d.key(), "pk"));
    }

    private static Supplier<RuntimeException> simulated() {
        return () -> SdkClientException.create("simulated");
    }

    /** 대상 쓰기 전에 실패한 실행은 대상에 아무것도 남기지 않고, 잠금을 풀어 다음 실행이 막히지 않는다(G-2 기준 2). */
    @Test
    void runRecordSaveFailureWritesNothingToTargetAndReleasesLock() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore failing = new DynamoRunStore(faulty("putItem", putRecord(), simulated(), false, hits),
                t.run(), t.identity(), t.status());

        assertThatThrownBy(() -> runner(new MemorySource(TransferTestFixtures.sample()), target, failing).run(write()))
                .isInstanceOf(RuntimeException.class);

        assertThat(hits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();
        store(t).acquireRunLock("after-failure");
        store(t).releaseRunLock("after-failure");
    }

    /** 목록 조각이 중간에서 끊기면 기록이 없으므로 목록은 완전하다고 읽히지 않고, 대상 쓰기는 0건이다(G-2 기준 3). */
    @Test
    void partialListSaveLeavesNoRecordAndWritesNothingToTarget() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore failing = new DynamoRunStore(faulty("putItem", putChunk("000001"), simulated(), false, hits),
                t.run(), t.identity(), t.status(), 1);
        List<MigratedItem> copies = List.of(copy("a-1", 1L), copy("a-2", 2L), copy("a-3", 3L));

        failing.acquireRunLock("partial-run");
        assertThatThrownBy(() -> failing.beginRun("partial-run", true, "partial-run", copies))
                .isInstanceOf(RuntimeException.class);
        store(t).releaseRunLock("partial-run");

        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).lookupFirstRun(List.of("partial-run")).refusal()).isEqualTo("UNKNOWN_RUN_ID");
        assertThat(target.scanAllItems()).isEmpty();
    }

    /** 목록이 모두 저장되면 되돌리기 판정이 같은 목록을 돌려주고, 되돌림 집합이 기록되면 그 집합만 통과한다. */
    @Test
    void completeListReadsBackAndRollbackMarkIsRecordedPerSet() {
        Tables t = freshTables();
        List<MigratedItem> copies = List.of(copy("a-1", 1L), copy("a-2", 2L), copy("a-3", 3L));
        DynamoRunStore s = new DynamoRunStore(client, t.run(), t.identity(), t.status(), 1);
        s.acquireRunLock("whole-run");
        s.beginRun("whole-run", true, "whole-run", copies);
        s.releaseRunLock("whole-run");

        RunStore.FirstRunLookup before = s.lookupFirstRun(List.of("whole-run"));
        assertThat(before.refusal()).isNull();
        assertThat(before.copies()).isEqualTo(copies);
        assertThat(before.rollbackGroup()).isNull();

        s.markRolledBack(List.of("whole-run"), Map.of("accountsTargeted", 0L));
        RunStore.FirstRunLookup after = s.lookupFirstRun(List.of("whole-run"));
        assertThat(after.refusal()).isNull();
        assertThat(after.rollbackGroup()).isEqualTo("whole-run");
    }

    /** 저장된 목록 조각이 하나 빠졌으면 판정은 LIST_INCOMPLETE다. 되돌리기는 아무것도 지우지 않는다. */
    @Test
    void listIncompleteIsRefusedWhenAChunkIsMissing() {
        Tables t = freshTables();
        DynamoRunStore s = new DynamoRunStore(client, t.run(), t.identity(), t.status(), 1);
        s.acquireRunLock("broken");
        s.beginRun("broken", true, "broken", List.of(copy("a-1", 1L), copy("a-2", 2L)));
        s.releaseRunLock("broken");
        client.deleteItem(DeleteItemRequest.builder().tableName(t.run())
                .key(Map.of("pk", AttributeValue.builder().s("RUN#broken").build(),
                        "sk", AttributeValue.builder().s("LIST#000001").build())).build());

        assertThat(s.lookupFirstRun(List.of("broken")).refusal()).isEqualTo("LIST_INCOMPLETE");
    }

    /** 잠금은 명시적으로 풀 때까지 남고, 다른 소유자는 풀 수 없다(G-2 기준 4). */
    @Test
    void secondRunLockIsRefusedUntilItsOwnerReleasesIt() {
        Tables t = freshTables();
        DynamoRunStore first = store(t);
        DynamoRunStore second = store(t);
        first.acquireRunLock("run-a");

        assertThatThrownBy(() -> second.acquireRunLock("run-b"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("잠금");
        second.releaseRunLock("run-b");
        assertThatThrownBy(() -> second.acquireRunLock("run-c")).isInstanceOf(IllegalStateException.class);

        first.releaseRunLock("run-a");
        second.acquireRunLock("run-b");
        second.releaseRunLock("run-b");
    }

    /** 체크포인트를 읽은 뒤 다른 쓰기가 끼면 저장을 거절한다(조건부 쓰기). */
    @Test
    void checkpointSaveRefusedWhenChangedAfterRead() {
        Tables t = freshTables();
        DynamoRunStore a = store(t);
        DynamoRunStore b = store(t);
        a.save(new Checkpoint("", 0L, VERSION, Map.of(), "s", "t", List.of("r1")));
        a.load();
        b.load();
        a.save(new Checkpoint("acc-1", 1L, VERSION, Map.of(), "s", "t", List.of("r1")));

        assertThatThrownBy(() -> b.save(new Checkpoint("acc-2", 2L, VERSION, Map.of(), "s", "t", List.of("r1"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("바뀌었다");
        assertThat(store(t).load().orElseThrow().lastAccountId()).isEqualTo("acc-1");
    }

    /** 응답이 유실됐지만 실제로 저장됐으면(writeId 일치) 성공으로 보고 다시 쓰지 않는다(G-2 기준 5). */
    @Test
    void lostResponseWithStoredRecordReadsBackAndDoesNotRewrite() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(faulty("putItem", putRecord(), simulated(), true, hits),
                t.run(), t.identity(), t.status());

        s.acquireRunLock("lost-stored");
        s.beginRun("lost-stored", true, "lost-stored", List.of());
        s.endRun("lost-stored", Map.of());

        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).runInfo("lost-stored")).isNotNull();
    }

    /** 응답이 유실되고 저장도 안 됐으면 멈춘다. 같은 내용을 다시 쓰지 않는다(G-2 기준 5). */
    @Test
    void lostResponseWithoutStoredRecordStopsWithoutRewrite() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(faulty("putItem", putRecord(), simulated(), false, hits),
                t.run(), t.identity(), t.status());

        s.acquireRunLock("lost-absent");
        assertThatThrownBy(() -> s.beginRun("lost-absent", true, "lost-absent", List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("다시 쓰지 않는다");
        assertThat(hits.get()).isEqualTo(1);
    }

    /**
     * SDK 자동 재시도로 첫 요청은 저장되고 재시도가 조건 실패로 돌아온 경우다. writeId가 자기 것이면 진행하고,
     * 같은 실행 id의 다른 쓰기가 먼저 있었으면 거절한다.
     */
    @Test
    void conditionalFailureAfterStoredWriteReadsBackByWriteId() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(
                faulty("putItem", putRecord(), () -> ConditionalCheckFailedException.builder().message("simulated").build(),
                        true, hits),
                t.run(), t.identity(), t.status());

        s.acquireRunLock("retry-stored");
        s.beginRun("retry-stored", true, "retry-stored", List.of());
        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).runInfo("retry-stored")).isNotNull();
        store(t).releaseRunLock("retry-stored");

        store(t).acquireRunLock("dup");
        store(t).beginRun("dup", true, "dup", List.of());
        store(t).releaseRunLock("dup");
        assertThatThrownBy(() -> store(t).beginRun("dup", true, "dup", List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("이미 있다");
    }

    /** 색인 갱신이 실패하면 실행은 멈추고 대상에는 아무것도 쓰이지 않는다. 잠금도 풀린다(MINOR-5). */
    @Test
    void indexFailureWritesNothingToTargetAndReleasesLock() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore failing = new DynamoRunStore(faulty("updateItem", updateIndex(), simulated(), false, hits),
                t.run(), t.identity(), t.status());

        assertThatThrownBy(() -> runner(new MemorySource(TransferTestFixtures.sample()), target, failing).run(write()))
                .isInstanceOf(RuntimeException.class);

        assertThat(hits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();
        store(t).acquireRunLock("after-index");
        store(t).releaseRunLock("after-index");
    }

    /** 색인 응답이 유실됐지만 실제로 들어갔으면 다시 더하지 않고 진행한다(MINOR-5). */
    @Test
    void indexLostResponseStoredIsNotRewritten() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(faulty("updateItem", updateIndex(), simulated(), true, hits),
                t.run(), t.identity(), t.status());

        s.acquireRunLock("index-lost");
        s.beginRun("index-lost", true, "index-lost", List.of());
        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).indexedRunIds()).contains("index-lost");
    }

    /** 실행 기록에 시작·종료 시각과 되돌림 결과가 남고, 색인은 체크포인트를 비운 뒤에도 실행 id를 잃지 않는다(MINOR-5). */
    @Test
    void recordCarriesTimesAndRollbackResultAndIndexSurvivesClear() {
        Tables t = freshTables();
        DynamoRunStore s = store(t);
        s.acquireRunLock("meta");
        s.beginRun("meta", true, "meta", List.of(copy("a-1", 1L)));
        s.endRun("meta", Map.of("UNCHANGED", 1L));
        s.markRolledBack(List.of("meta"), Map.of("accountsTargeted", 0L, "itemsTargeted", 0L));
        s.save(new Checkpoint("", 0L, VERSION, Map.of(), "s", "t", List.of("meta")));
        s.clear();

        Map<String, AttributeValue> record = client.getItem(GetItemRequest.builder().tableName(t.run())
                .key(Map.of("pk", AttributeValue.builder().s("RUN#meta").build(),
                        "sk", AttributeValue.builder().s("RECORD").build())).consistentRead(true).build()).item();
        assertThat(record.get("startedAt").n()).isNotNull();
        assertThat(record.get("endedAt").n()).isNotNull();
        assertThat(record.get("rolledAt").n()).isNotNull();
        assertThat(record.get("rollbackCounts").m()).containsKeys("accountsTargeted", "itemsTargeted");
        assertThat(record.get("firstRunId").s()).isEqualTo("meta");
        assertThat(store(t).indexedRunIds()).contains("meta");
        assertThat(store(t).load()).isEmpty();
    }

    /** 실행 기록 테이블이 이관 대상 테이블과 같으면 어댑터를 만들지 않는다. */
    @Test
    void refusesRunTableEqualToATargetTable() {
        Tables t = freshTables();
        assertThatThrownBy(() -> new DynamoRunStore(client, t.identity(), t.identity(), t.status()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DynamoRunStore(client, t.status(), t.identity(), t.status()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 체크포인트를 지워도 실행 기록과 목록은 남는다. */
    @Test
    void clearKeepsRunRecordsAndPreloadList() {
        Tables t = freshTables();
        DynamoRunStore s = store(t);
        s.acquireRunLock("keep-run");
        s.save(new Checkpoint("", 0L, VERSION, Map.of(), "s", "t", List.of("keep-run")));
        s.beginRun("keep-run", true, "keep-run", List.of(copy("a-1", 1L)));
        s.markReachedEnd("keep-run");
        s.endRun("keep-run", Map.of());

        s.clear();

        assertThat(store(t).load()).isEmpty();
        assertThat(store(t).lookupFirstRun(List.of("keep-run")).copies()).isEqualTo(List.of(copy("a-1", 1L)));
        assertThat(store(t).reachedEnd("keep-run")).isTrue();
    }

    /** 저장된 항목에는 계정 번호와 다섯 값만 들어가며, 이메일·해시·로그인 ID 같은 값은 들어가지 않는다. */
    @Test
    void storedListHoldsOnlyAccountIdAndFiveValues() {
        Tables t = freshTables();
        String protectedValue = "secret-login-" + UUID.randomUUID();
        MigratedItem withExtra = new MigratedItem(Table.ACCOUNT_STATUS, "a-9", null,
                Map.of("version", 9L, "accountStatus", "ACTIVE", "email", protectedValue));
        store(t).acquireRunLock("content-run");
        store(t).beginRun("content-run", true, "content-run", List.of(withExtra));
        store(t).releaseRunLock("content-run");

        List<String> top = new ArrayList<>();
        for (Map<String, AttributeValue> item : client.scanPaginator(ScanRequest.builder().tableName(t.run()).build()).items()) {
            top.addAll(item.keySet());
            assertThat(item.toString()).doesNotContain(protectedValue);
        }
        assertThat(top).doesNotContain("email");
        assertThat(Set.of("pk", "sk", "writeId", "firstRun", "firstRunId", "startedAt", "chunks", "copies", "reachedEnd",
                "endedCounts", "endedAt", "owner", "ver", "lastAccountId", "processed", "toolVersion", "counts", "sourceId",
                "targetId", "runIds", "rollbackGroup", "rolledAt", "rollbackCounts")).containsAll(top);
    }

    /** 중단 뒤 새 어댑터와 새 Runner로 재개하고, 전체 되돌리기를 한다(G-2 기준 1). */
    @Test
    void interruptResumeThenFullRollbackWithNewAdapterAndRunner() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();

        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t)).run(write(), ids::add))
                .isInstanceOf(TransferException.class);
        target.failWriteAt = -1;
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);

        IdentityTransferRunner.WholeRollbackReport report = rollbackAll(store(t), target, source, ids);
        assertThat(report.complete()).isTrue();
        assertThat(target.scanAllItems()).isEmpty();
    }

    /**
     * 되돌리기 두 번(같은 집합, 두 번째도 완료), 완료 표시와 체크포인트 비우기 사이 중단(쓰기는 이어 하지 않고,
     * 같은 되돌리기를 다시 실행하면 끝까지 간다)을 DynamoDB Local로 확인한다(MINOR-1).
     */
    @Test
    void rollbackTwiceAndInterruptionBetweenMarkAndClear() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);

        AtomicInteger clearHits = new AtomicInteger();
        DynamoRunStore broken = new DynamoRunStore(faulty("deleteItem", deleteCheckpoint(), simulated(), false, clearHits),
                t.run(), t.identity(), t.status());
        assertThatThrownBy(() -> rollbackAll(broken, target, source, ids)).isInstanceOf(RuntimeException.class);
        assertThat(clearHits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();
        assertThat(store(t).load()).isPresent();

        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t)).run(write()))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("되돌린");
        assertThat(target.scanAllItems()).isEmpty();

        IdentityTransferRunner.WholeRollbackReport again = rollbackAll(store(t), target, source, ids);
        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
        assertThat(store(t).load()).isEmpty();

        IdentityTransferRunner.WholeRollbackReport third = rollbackAll(store(t), target, source, ids);
        assertThat(third.complete()).isTrue();
        assertThat(third.rollback().accountsTargeted()).isZero();
    }

    /**
     * 되돌리기가 두 번째 실행의 완료 표시만 실패한다. 표시가 일부만 남은 같은 집합은 다시 실행하면 끝까지 가고,
     * 그 사이 쓰기 실행은 표시가 남은 체크포인트를 이어 하지 않는다(N1).
     */
    @Test
    void partialRolledMarkRerunCompletesAndWriteIsRefused() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();

        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t)).run(write(), ids::add))
                .isInstanceOf(TransferException.class);
        target.failWriteAt = -1;
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);
        assertThat(ids).hasSize(2);
        String second = ids.get(1);

        AtomicInteger markHits = new AtomicInteger();
        Predicate<Object> secondRecord = r -> r instanceof UpdateItemRequest u
                && ("RUN#" + second).equals(str(u.key(), "pk")) && "RECORD".equals(str(u.key(), "sk"));
        DynamoRunStore broken = new DynamoRunStore(faulty("updateItem", secondRecord, simulated(), false, markHits),
                t.run(), t.identity(), t.status());
        assertThatThrownBy(() -> rollbackAll(broken, target, source, ids)).isInstanceOf(RuntimeException.class);
        assertThat(markHits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();

        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t)).run(write()))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("되돌린");
        assertThat(target.scanAllItems()).isEmpty();

        IdentityTransferRunner.WholeRollbackReport again = rollbackAll(store(t), target, source, ids);
        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
        assertThat(store(t).runInfo(ids.get(0)).rollbackGroup()).isNotNull();
        assertThat(store(t).runInfo(second).rollbackGroup()).isNotNull();
    }

    /** 잠금 보유자의 소유자, 종류, 잡은 시각을 읽는다. 해제하면 보이지 않는다(N2). */
    @Test
    void lockHolderShowsOwnerKindAndTimeUntilReleased() {
        Tables t = freshTables();
        DynamoRunStore s = store(t);
        assertThat(s.lockHolder()).isNull();
        s.acquireRunLock("rollback-held");
        RunStore.LockInfo held = s.lockHolder();
        assertThat(held.owner()).isEqualTo("rollback-held");
        assertThat(held.kind()).isEqualTo("ROLLBACK");
        assertThat(held.acquiredAt()).isNotBlank();
        s.releaseRunLock("rollback-held");
        assertThat(s.lockHolder()).isNull();
    }

    /** 되돌리기는 끝났는데 잠금 해제가 실패하면 조용히 넘기지 않고 소유자를 알린다(N2). */
    @Test
    void rollbackReportsWhenUnlockFailsAfterItSucceeded() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);

        AtomicInteger unlockHits = new AtomicInteger();
        Predicate<Object> lockDelete = r -> r instanceof DeleteItemRequest d && "LOCK".equals(str(d.key(), "pk"));
        DynamoRunStore broken = new DynamoRunStore(faulty("deleteItem", lockDelete, simulated(), false, unlockHits),
                t.run(), t.identity(), t.status());
        Throwable thrown = catchThrowable(() -> rollbackAll(broken, target, source, ids));
        assertThat(thrown).isInstanceOf(IdentityTransferPorts.RollbackCompletedUnlockFailed.class)
                .hasMessageContaining("잠금 해제에 실패");
        IdentityTransferPorts.RollbackCompletedUnlockFailed failed = (IdentityTransferPorts.RollbackCompletedUnlockFailed) thrown;
        assertThat(failed.owner()).startsWith("rollback-");
        assertThat(failed.result()).isInstanceOf(IdentityTransferRunner.WholeRollbackReport.class);
        assertThat(((IdentityTransferRunner.WholeRollbackReport) failed.result()).complete()).isTrue();
        assertThat(unlockHits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();
        assertThat(store(t).lockHolder()).isNotNull();
    }

    /** 쓰기 실행이 잠금을 쥐면 되돌리기는 지우기 전에 거절하고, 되돌리기가 쥐면 쓰기는 대상 쓰기 전에 멈춘다(MINOR-2). */
    @Test
    void writeAndRollbackRefuseEachOtherThroughTheLock() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);
        int before = target.scanAllItems().size();

        store(t).acquireRunLock("run-held");
        assertThatThrownBy(() -> rollbackAll(store(t), target, source, ids)).isInstanceOf(RuntimeException.class);
        assertThat(target.scanAllItems()).hasSize(before);
        store(t).releaseRunLock("run-held");

        store(t).acquireRunLock("rollback-held");
        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t)).run(write()))
                .isInstanceOf(RuntimeException.class);
        assertThat(target.scanAllItems()).hasSize(before);
        store(t).releaseRunLock("rollback-held");

        assertThat(rollbackAll(store(t), target, source, ids).complete()).isTrue();
        store(t).acquireRunLock("probe");
        store(t).releaseRunLock("probe");
    }
}
