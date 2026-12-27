package com.ranikunlabs.platform.identity.migration;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Checkpoint;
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
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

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

import static org.assertj.core.api.Assertions.assertThat;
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

    private static IdentityTransferRunner runner(MemorySource source, DynamoTransferTestTarget target, DynamoRunStore store) {
        return new IdentityTransferRunner(TransferTestFixtures.KEYER, source, target, store);
    }

    private static Options write() {
        return Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of());
    }

    private static IdentityTransferRunner.PreloadCheck firstRunCheck(List<MigratedItem> copies) {
        return new IdentityTransferRunner.PreloadCheck(new IdentityTransferRunner.PreloadCheckReport(
                false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
    }

    private static MigratedItem copy(String accountId, long version) {
        return new MigratedItem(Table.ACCOUNT_STATUS, accountId, null,
                Map.of("version", version, "accountStatus", "ACTIVE"));
    }

    /** 특정 요청 종류 앞에서 실패를 주입하는 클라이언트. mode: "fail-before"는 쓰지 않고 던지고, "fail-after"는 쓴 뒤 던진다. */
    private static DynamoDbClient failingPut(Predicate<PutItemRequest> which, String mode, AtomicInteger hits) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoRunStoreTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("putItem") && args.length == 1 && args[0] instanceof PutItemRequest req
                            && which.test(req)) {
                        hits.incrementAndGet();
                        if (mode.equals("fail-after")) {
                            client.putItem(req);
                        }
                        throw SdkClientException.create("simulated lost response");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static boolean isRecord(PutItemRequest r) {
        return r.item().get("sk") != null && "RECORD".equals(r.item().get("sk").s());
    }

    private static Predicate<PutItemRequest> isListChunk(String index) {
        return r -> r.item().get("sk") != null && r.item().get("sk").s().equals("LIST#" + index);
    }

    /** 이 시험은 실행 기록 저장이 실패하면 대상에는 아무것도 쓰이지 않는다(G-2 기준 2). */
    @Test
    void runRecordSaveFailureWritesNothingToTarget() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore failing = new DynamoRunStore(failingPut(DynamoRunStoreTest::isRecord, "fail-before", hits),
                t.run(), t.identity(), t.status());

        assertThatThrownBy(() -> runner(new MemorySource(TransferTestFixtures.sample()), target, failing).run(write()))
                .isInstanceOf(RuntimeException.class);

        assertThat(hits.get()).isEqualTo(1);
        assertThat(target.scanAllItems()).isEmpty();
        // 실패 뒤 잠금은 풀려 있어야 한다. 다음 실행이 잠금 때문에 막히면 안 된다.
        store(t).beginRun("after-failure", true, List.of());
        store(t).endRun("after-failure", Map.of());
    }

    /** 적재 전 목록 조각이 중간에서 끊기면 실행 기록이 없으므로 목록은 완전하다고 읽히지 않는다(G-2 기준 3). */
    @Test
    void partialListSaveIsNotReadAsCompleteAndWritesNothingToTarget() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore failing = new DynamoRunStore(
                failingPut(isListChunk("000001"), "fail-before", hits), t.run(), t.identity(), t.status(), 1);
        List<MigratedItem> copies = List.of(copy("a-1", 1L), copy("a-2", 2L), copy("a-3", 3L));

        assertThatThrownBy(() -> failing.beginRun("partial-run", true, copies)).isInstanceOf(RuntimeException.class);

        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).firstRunPreload(List.of("partial-run"))).isEmpty();
        assertThat(target.scanAllItems()).isEmpty();
    }

    /** 목록이 모두 저장되면 되돌림 때 같은 내용이 돌아온다. 되돌림 표시 뒤에는 다시 읽히지 않는다. */
    @Test
    void completeListReadsBackAndIsRefusedAfterRollbackMarker() {
        Tables t = freshTables();
        List<MigratedItem> copies = List.of(copy("a-1", 1L), copy("a-2", 2L), copy("a-3", 3L));
        DynamoRunStore s = new DynamoRunStore(client, t.run(), t.identity(), t.status(), 1);
        s.beginRun("whole-run", true, copies);

        assertThat(s.firstRunPreload(List.of("whole-run"))).contains(copies);
        s.markRolledBack(List.of("whole-run"));
        assertThat(s.firstRunPreload(List.of("whole-run"))).isEmpty();
    }

    /** 두 번째 동시 실행은 대상 쓰기 전에 멈춘다. 잠금은 명시적으로 풀 때까지 유지된다(G-2 기준 4). */
    @Test
    void secondConcurrentRunStopsBeforeAnyWriteAndLockIsReleasedExplicitly() {
        Tables t = freshTables();
        DynamoRunStore first = store(t);
        DynamoRunStore second = store(t);
        first.beginRun("run-a", true, List.of());

        assertThatThrownBy(() -> second.beginRun("run-b", true, List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("잠금");
        assertThat(store(t).firstRunPreload(List.of("run-b"))).isEmpty();

        first.endRun("run-a", Map.of());
        second.beginRun("run-b", false, List.of());
        second.endRun("run-b", Map.of());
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

    /** 응답이 유실됐지만 실제로 저장됐으면 성공으로 보고 다시 쓰지 않는다(G-2 기준 5). */
    @Test
    void lostResponseWithStoredRecordReadsBackAndDoesNotRewrite() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(failingPut(DynamoRunStoreTest::isRecord, "fail-after", hits),
                t.run(), t.identity(), t.status());

        s.beginRun("lost-stored", true, List.of());
        s.endRun("lost-stored", Map.of());

        assertThat(hits.get()).isEqualTo(1);
        assertThat(store(t).reachedEnd("lost-stored")).isFalse();
    }

    /** 응답이 유실되고 저장도 안 됐으면 멈춘다. 같은 내용을 다시 쓰지 않는다. */
    @Test
    void lostResponseWithoutStoredRecordStopsWithoutRewrite() {
        Tables t = freshTables();
        AtomicInteger hits = new AtomicInteger();
        DynamoRunStore s = new DynamoRunStore(failingPut(DynamoRunStoreTest::isRecord, "fail-before", hits),
                t.run(), t.identity(), t.status());

        assertThatThrownBy(() -> s.beginRun("lost-absent", true, List.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("다시 쓰지 않는다");
        assertThat(hits.get()).isEqualTo(1);
    }

    /** 실행 기록 테이블이 이관 대상 테이블과 같으면 만들지 않는다. */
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
        s.save(new Checkpoint("", 0L, VERSION, Map.of(), "s", "t", List.of("keep-run")));
        s.beginRun("keep-run", true, List.of(copy("a-1", 1L)));
        s.markReachedEnd("keep-run");

        s.clear();

        assertThat(store(t).load()).isEmpty();
        assertThat(store(t).firstRunPreload(List.of("keep-run"))).contains(List.of(copy("a-1", 1L)));
        assertThat(store(t).reachedEnd("keep-run")).isTrue();
    }

    /** 저장된 항목에는 계정 번호와 다섯 값만 들어가며, 이메일·해시·로그인 ID 같은 값은 들어가지 않는다. */
    @Test
    void storedListHoldsOnlyAccountIdAndFiveValues() {
        Tables t = freshTables();
        String protectedValue = "secret-login-" + UUID.randomUUID();
        MigratedItem withExtra = new MigratedItem(Table.ACCOUNT_STATUS, "a-9", null,
                Map.of("version", 9L, "accountStatus", "ACTIVE", "email", protectedValue));
        store(t).beginRun("content-run", true, List.of(withExtra));

        List<String> top = new ArrayList<>();
        for (Map<String, AttributeValue> item : client.scanPaginator(
                software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder().tableName(t.run()).build()).items()) {
            top.addAll(item.keySet());
            assertThat(item.toString()).doesNotContain(protectedValue);
        }
        assertThat(top).doesNotContain("email");
        assertThat(Set.of("pk", "sk", "writeId", "firstRun", "chunks", "copies", "rolledBack", "reachedEnd",
                "endedCounts", "owner", "ver", "lastAccountId", "processed", "toolVersion", "counts", "sourceId",
                "targetId", "runIds")).containsAll(top);
    }

    /** 대상 쓰기 전에 기록을 확인하는 것을 포함한 왕복: 중단 뒤 새 어댑터와 새 Runner로 재개하고 전체 되돌림을 한다(G-2 기준 1). */
    @Test
    void interruptResumeThenFullRollbackWithNewAdapterAndRunner() {
        Tables t = freshTables();
        DynamoTransferTestTarget target = target(t);
        Snapshot source = TransferTestFixtures.sample();
        List<String> ids = new ArrayList<>();

        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(new MemorySource(source), target, store(t))
                .run(write(), ids::add)).isInstanceOf(TransferException.class);
        target.failWriteAt = -1;
        runner(new MemorySource(source), target, store(t)).run(write(), ids::add);

        DynamoRunStore fresh = store(t);
        List<MigratedItem> stored = fresh.firstRunPreload(ids).orElseThrow();
        IdentityTransferRunner.WholeRollbackReport report = runner(new MemorySource(source), target, store(t))
                .rollbackAllRuns(ids, firstRunCheck(stored), new MemorySource(source), 100, true, false);

        assertThat(report.complete()).isTrue();
        assertThat(target.scanAllItems()).isEmpty();
    }
}
