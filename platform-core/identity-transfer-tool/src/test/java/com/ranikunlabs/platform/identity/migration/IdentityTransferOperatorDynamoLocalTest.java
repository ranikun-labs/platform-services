package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Deps;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

/**
 * 명령 왕복을 DynamoDB Local에서 본다. 테이블 이름은 실제 규칙(구분과 리허설 번호)을 그대로 쓰고,
 * 엔드포인트는 이 시험 코드의 클라이언트에만 있다.
 */
class IdentityTransferOperatorDynamoLocalTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String LOCAL_ARN_REGION = "ddblocal";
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
                .region(Region.of(REGION))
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

    private static AttributeDefinition attr(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    /** 구분 STAGING과 리허설 번호로 만들어지는 세 테이블 중 식별과 적재에 필요한 둘을 만든다(진행 기록은 명령이 만든다). */
    private static void createStagingIdentityTables(String rehearsal) {
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        client.createTable(CreateTableRequest.builder().tableName(names.identity())
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(names.accountStatus())
                .attributeDefinitions(attr("accountId"))
                .keySchema(key("accountId", KeyType.HASH))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
    }

    /** 진행 기록 테이블까지 만든다. 명령의 쓰기 전에 있어야 하는 테이블이다. */
    private static void createRunTable(String rehearsal) {
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        client.createTable(CreateTableRequest.builder().tableName(names.runStore())
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
    }

    /** 네트워크 호출을 셈하는 접점. 원천은 주어진 것을 쓴다. */
    static final class TestDeps implements Deps {
        final AtomicInteger dynamoCalls = new AtomicInteger();
        final AtomicInteger sourceCalls = new AtomicInteger();
        final Source source;
        final DynamoDbClient clientOverride;
        StatusWritePacer pacerOverride;

        TestDeps(Source source, DynamoDbClient clientOverride) {
            this.source = source;
            this.clientOverride = clientOverride;
        }

        /** 연결 시험용: 쓰기 속도 예약기를 바꾼다. 기본은 끈 예약기다. */
        TestDeps withPacer(StatusWritePacer pacer) {
            this.pacerOverride = pacer;
            return this;
        }

        @Override
        public DynamoDbClient dynamo(String region) {
            dynamoCalls.incrementAndGet();
            return clientOverride;
        }

        @Override
        public Source openSource() {
            sourceCalls.incrementAndGet();
            return source;
        }

        @Override
        public StatusWritePacer pacer() {
            return pacerOverride != null ? pacerOverride : StatusWritePacer.unpaced();
        }

        public EmailIndexKeyer keyer() {
            return TransferTestFixtures.KEYER;
        }

        /** DynamoDB Local이 ARN에 쓰는 리전 표기. 요청 리전과 다르다. 시험 접점에서만 맞춘다. */
        @Override
        public String arnRegion(String region) {
            return LOCAL_ARN_REGION;
        }
    }

    /** n번째 대상 쓰기부터 실패하는 클라이언트. 쓰기 도중 중단을 흉내 낸다(실행 id는 이미 알려진 뒤다). */
    static DynamoDbClient failingWriteClient(int nth) {
        AtomicInteger writes = new AtomicInteger();
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems") && writes.incrementAndGet() == nth) {
                        throw software.amazon.awssdk.core.exception.SdkClientException.create("simulated interruption");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static int run(Deps deps, ByteArrayOutputStream out, ByteArrayOutputStream err, String... args) {
        return IdentityTransferOperator.run(args, deps, new PrintStream(out, true), new PrintStream(err, true));
    }

    private static String[] split(String rehearsal, String command, String... extra) {
        List<String> args = new ArrayList<>();
        args.add(command);
        args.add("--env");
        args.add("stg");
        args.add("--rehearsal");
        args.add(rehearsal);
        args.add("--aws-account");
        args.add(ACCOUNT);
        args.add("--region");
        args.add(REGION);
        args.addAll(List.of(extra));
        return args.toArray(new String[0]);
    }

    private static List<String> runIdsFrom(String out) {
        List<String> ids = new ArrayList<>();
        for (String line : out.split("\n")) {
            if (line.startsWith("실행 ID: ")) {
                ids.add(line.substring("실행 ID: ".length()).trim());
            }
        }
        return ids;
    }

    /** 명령의 점검, 적재(중단), 잠금 풀기, 재개, 재비교, 되돌리기를 한 번씩 거친다. */
    @Test
    void checkLoadInterruptUnlockResumeRecompareRollbackRoundTrip() {
        String rehearsal = "41";
        createStagingIdentityTables(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);

        // 진행 기록 테이블이 없어도 상태 보기는 "없음"으로 끝난다.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int statusCode = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "status"));
        assertThat(statusCode).as(err.toString() + out).isZero();
        assertThat(out.toString()).contains("진행 기록: 없음");

        // 점검은 쓰지 않는다. 진행 기록 테이블이 필요하므로 먼저 만든다.
        createRunTable(rehearsal);
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "check")))
                .isZero();
        assertThat(out.toString()).contains(names.identity()).contains("쓰지 않음");

        // 적재는 첫 페이지 뒤 중단된다. 실행 ID는 출력되고 종료 코드는 오류다.
        out.reset();
        int interrupted = run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"));
        assertThat(interrupted).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        List<String> ids = runIdsFrom(out.toString());
        assertThat(ids).hasSize(1);

        // 잠금이 남았다고 가정하고 잘못된 소유자는 풀지 못하며, 맞는 소유자는 푼다.
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        lockStore.acquireRunLock("run-dead-process");
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "unlock", "--owner", "run-other", "--confirm-process-ended")))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(lockStore.lockHolder().owner()).isEqualTo("run-dead-process");
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "unlock", "--owner", "run-dead-process", "--confirm-process-ended")))
                .isZero();
        assertThat(lockStore.lockHolder()).isNull();

        // 재개: 체크포인트부터 끝까지 쓴다. 되돌리기 집합은 중단된 실행과 재개 실행을 모두 담아야 한다.
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        assertThat(out.toString()).contains("적재 완료");
        List<String> allIds = new ArrayList<>(ids);
        allIds.addAll(runIdsFrom(out.toString()));
        assertThat(allIds).hasSize(2);

        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "recompare"))).isZero();

        // 되돌리기: 확인 없이는 거절하고, 확인하면 집합 전부를 지운다.
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", allIds))))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        out.reset();
        int rolled = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", allIds), "--confirm-rollback"));
        assertThat(rolled).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
        assertThat(out.toString()).contains("되돌리기 완료");
        assertThat(client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count()).isZero();
    }

    /** 되돌리기 뒤 잠금 해제만 실패하면 종료 코드 4와 소유자를 알리고, 결과 줄을 잃지 않는다(N2). */
    @Test
    void rollbackThatCompletesButCannotUnlockExitsFour() {
        String rehearsal = "42";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());

        AtomicInteger unlockHits = new AtomicInteger();
        Predicate<Object> lockDelete = r -> r instanceof DeleteItemRequest d
                && d.key().containsKey("pk") && "LOCK".equals(d.key().get("pk").s());
        DynamoDbClient failingUnlock = (DynamoDbClient) Proxy.newProxyInstance(
                IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteItem") && args != null && args.length == 1 && lockDelete.test(args[0])) {
                        unlockHits.incrementAndGet();
                        throw software.amazon.awssdk.core.exception.SdkClientException.create("simulated");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingUnlock), out, err,
                split(rehearsal, "rollback", "--run-ids", ids.get(0), "--confirm-rollback"));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_ROLLBACK_UNLOCK_FAILED);
        assertThat(out.toString()).contains("되돌리기 완료, 잠금 남음").contains("rollback-");
        assertThat(unlockHits.get()).isEqualTo(1);
    }

    /** 실제 ARN과 입력 계정이 다르면 첫 읽기 전에 거절한다. 원천은 열리지 않는다. */
    @Test
    void arnMismatchRefusesBeforeTheSourceIsOpened() {
        String rehearsal = "43";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        TestDeps deps = new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), client);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String[] args = {"check", "--env", "stg", "--rehearsal", rehearsal, "--aws-account", "111111111111", "--region", REGION};
        assertThat(run(deps, out, err, args)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(deps.sourceCalls.get()).isZero();
        assertThat(err.toString()).contains("ARN");
    }

    /** 쓰기 메서드를 셈하는 클라이언트. 재비교는 쓰기가 0건이어야 한다. */
    static DynamoDbClient writeCountingClient(AtomicInteger writes) {
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("transactWriteItems") || name.equals("putItem") || name.equals("updateItem")
                            || name.equals("deleteItem") || name.equals("batchWriteItem")) {
                        writes.incrementAndGet();
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 재비교: 적재 뒤 일치하면 0, 항목 하나를 바꾸면 1로 끝나고, 쓰기는 0건이다(설계 4.4, G-6). */
    @Test
    void recompareIsReadOnlyAndExitsOneAfterOneItemChanges() {
        String rehearsal = "44";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();

        AtomicInteger writes = new AtomicInteger();
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), writeCountingClient(writes)), out, err,
                split(rehearsal, "recompare"))).as(err.toString() + out).isZero();
        assertThat(writes.get()).isZero();
        assertThat(out.toString()).contains("재비교 완료(일치)");

        client.updateItem(software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest.builder()
                .tableName(names.accountStatus())
                .key(java.util.Map.of("accountId", AttributeValue.builder().s(TransferTestFixtures.ANN.toString()).build()))
                .updateExpression("SET accountStatus = :v")
                .expressionAttributeValues(java.util.Map.of(":v", AttributeValue.builder().s("CHANGED").build()))
                .build());
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "recompare"))).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("재비교 미완료");
    }

    /** 옮길 수 없는 원천 계정이 있으면 적재는 미완료(종료 1)로 끝난다. */
    @Test
    void loadWithAnUnconvertibleSourceAccountExitsOne() {
        String rehearsal = "45";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot base = TransferTestFixtures.sample();
        List<IdentityMigrationModel.ExternalRow> externals = new ArrayList<>(base.externals());
        externals.add(new IdentityMigrationModel.ExternalRow(TransferTestFixtures.ANN, "finance-reference", "synthetic-sub-x", 1L));
        Snapshot broken = new Snapshot(base.accounts(), base.credentials(), externals);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(broken), client), out, err,
                split(rehearsal, "load", "--confirm-write"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("적재 미완료");
    }

    /** 되돌리기가 완료되지 않으면(원천에 없는 계정의 표식을 확인하지 못함) 종료 1이다. */
    @Test
    void rollbackThatDoesNotCompleteExitsOne() {
        String rehearsal = "46";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());

        Snapshot reduced = new Snapshot(source.accounts().stream()
                .filter(a -> !a.id().equals(TransferTestFixtures.CAROL)).toList(),
                source.credentials(), source.externals());
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(reduced), client), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("되돌리기 미완료");
    }

    /** 쓰기 메서드 호출을 세는 접점. 점검이 쓰지 않는다는 것을 확인할 때 쓴다. */
    static DynamoDbClient writeCounting(AtomicInteger writes) {
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    String n = method.getName();
                    if (n.equals("putItem") || n.equals("updateItem") || n.equals("deleteItem")
                            || n.equals("transactWriteItems") || n.equals("batchWriteItem")) {
                        writes.incrementAndGet();
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static long itemCount(String table) {
        return client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder().tableName(table).build()).count();
    }

    /** 테이블의 첫 항목을 직접 지운다(시험 준비용, 명령 밖의 쓰기). */
    private static void deleteFirstItem(String table, String... keyNames) {
        java.util.Map<String, AttributeValue> item = client.scan(
                software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder().tableName(table).build()).items().get(0);
        java.util.Map<String, AttributeValue> key = new java.util.HashMap<>();
        for (String k : keyNames) {
            key.put(k, item.get(k));
        }
        client.deleteItem(DeleteItemRequest.builder().tableName(table).key(key).build());
    }

    private static IdentityTransferOperator.Names stagingNames(String rehearsal) {
        return IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
    }

    /** 설계 4.4: 적재를 마치면 체크포인트가 끝 위치로 남고, 점검은 전환 판정으로 들어가 쓰지 않고 1·0을 낸다. */
    @Test
    void checkAfterAFullLoadIsSwitchableAndWritesNothing() {
        String rehearsal = "60";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        AtomicInteger writes = new AtomicInteger();
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), writeCounting(writes)), out, err,
                split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
        assertThat(out.toString().split("\n")[0]).startsWith("판정: 전환 가능 여부(체크포인트 있음");
        assertThat(out.toString()).contains("전환 판정: 4.4 첫 조건 통과");
        assertThat(writes.get()).isZero();
    }

    /** 적재 중단 뒤에는 체크포인트의 읽기 위치가 처음이 아니라 전환 불가(1)다. 쓰기는 0건이다. */
    @Test
    void checkAfterAnInterruptedLoadIsNotSwitchable() {
        String rehearsal = "61";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        AtomicInteger writes = new AtomicInteger();
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), writeCounting(writes)), out, err,
                split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("전환 판정: 전환 불가");
        assertThat(writes.get()).isZero();
    }

    /** 적재를 마친 뒤 대상 항목을 하나 지우면 전환 불가(1)다. 두 테이블 각각에서 확인한다. 쓰기는 0건이다. */
    @Test
    void checkAfterADamagedItemIsNotSwitchable() {
        for (String rehearsal : List.of("62", "63")) {
            createStagingIdentityTables(rehearsal);
            createRunTable(rehearsal);
            Snapshot source = TransferTestFixtures.sample();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                    split(rehearsal, "load", "--confirm-write"))).isZero();
            IdentityTransferOperator.Names names = stagingNames(rehearsal);
            if (rehearsal.equals("62")) {
                deleteFirstItem(names.identity(), "pk", "sk");
            } else {
                deleteFirstItem(names.accountStatus(), "accountId");
            }
            AtomicInteger writes = new AtomicInteger();
            out.reset();
            int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), writeCounting(writes)), out, err,
                    split(rehearsal, "check"));
            assertThat(code).as(rehearsal + ": " + err + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
            assertThat(out.toString()).contains("전환 판정: 전환 불가");
            assertThat(writes.get()).isZero();
        }
    }

    /** 되돌리기를 끝낸 뒤의 점검은 체크포인트가 지워졌으므로 적재 전 검사로 판정하고 0(적재 가능)을 낸다. 쓰기는 0건이다. */
    @Test
    void checkAfterARollbackJudgesPreLoadAndWritesNothing() {
        String rehearsal = "64";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"))).isZero();
        AtomicInteger writes = new AtomicInteger();
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), writeCounting(writes)), out, err,
                split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
        assertThat(out.toString().split("\n")[0]).startsWith("판정: 적재 전 검사(체크포인트 없음");
        assertThat(out.toString()).contains("적재 전 검사 결과: 적재 가능");
        assertThat(writes.get()).isZero();
    }

    /**
     * 되돌리기 거절 세 종류는 모두 종료 2이고, 사유 코드를 출력하며, 아무것도 지우지 않고, 잠금을 남기지 않는다.
     * 체크포인트에는 두 실행(중단 뒤 재개)이 있다. 모르는 id, 일부 id, 체크포인트와 다른 집합을 쓴다.
     */
    @Test
    void rollbackRefusalsExitTwoWithReasonCodesWithoutDeletingOrLocking() {
        String rehearsal = "65";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        List<String> first = runIdsFrom(out.toString());
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> resumed = runIdsFrom(out.toString());
        assertThat(first).hasSize(1);
        assertThat(resumed).hasSize(1);

        long identityBefore = itemCount(names.identity());
        long accountBefore = itemCount(names.accountStatus());
        String[][] cases = {
                {"unknown", first.get(0) + ",no-such-run"},
                {"partial", first.get(0)},
                {"other-set", resumed.get(0)},
        };
        String[] codes = {"UNKNOWN_RUN_ID", "RUN_LIST_MISMATCH", "RUN_LIST_MISMATCH"};
        for (int i = 0; i < cases.length; i++) {
            out.reset();
            err.reset();
            int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                    split(rehearsal, "rollback", "--run-ids", cases[i][1], "--confirm-rollback"));
            assertThat(code).as(cases[i][0] + ": " + err + out).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
            assertThat(err.toString()).as(cases[i][0]).contains(codes[i]);
            assertThat(itemCount(names.identity())).as(cases[i][0]).isEqualTo(identityBefore);
            assertThat(itemCount(names.accountStatus())).as(cases[i][0]).isEqualTo(accountBefore);
            assertThat(lockStore.lockHolder()).as(cases[i][0]).isNull();
        }
    }

    /** 쓰기가 시작된 뒤의 실패는 종료 3이다. 적재 중 두 번째 쓰기 실패, 되돌리기 중 두 번째 삭제 실패를 본다. */
    @Test
    void failureAfterWritesStartedExitsThree() {
        String loadRehearsal = "66";
        createStagingIdentityTables(loadRehearsal);
        createRunTable(loadRehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(loadRehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(err.toString()).startsWith("오류: ");
        assertThat(itemCount(stagingNames(loadRehearsal).identity())).isPositive();

        String rollbackRehearsal = "67";
        createStagingIdentityTables(rollbackRehearsal);
        createRunTable(rollbackRehearsal);
        out.reset();
        err.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rollbackRehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        IdentityTransferOperator.Names names = stagingNames(rollbackRehearsal);
        long before = itemCount(names.identity());
        out.reset();
        err.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rollbackRehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(err.toString()).startsWith("오류: ");
        assertThat(itemCount(names.identity())).isLessThan(before).isPositive();
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        assertThat(lockStore.lockHolder()).isNull();
    }

    /** 같은 잠금 행 접점: 해제 명령을 실제로 지운 뒤, 바로 다른 실행이 잠금을 잡는 상황을 만든다. */
    static DynamoDbClient replaceLockAfterDelete(String newOwner, AtomicInteger hits, IdentityTransferOperator.Names names) {
        Predicate<Object> lockDelete = r -> r instanceof DeleteItemRequest d && d.key().containsKey("pk") && "LOCK".equals(d.key().get("pk").s());
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    boolean del = method.getName().equals("deleteItem") && args != null && args.length == 1 && lockDelete.test(args[0]);
                    try {
                        Object result = method.invoke(client, args);
                        if (del) {
                            hits.incrementAndGet();
                            new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus()).acquireRunLock(newOwner);
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 잠금 행 해제 뒤 잠금 읽기가 실패하는 접점(확인 불가). */
    static DynamoDbClient unreadableLockAfterDelete(AtomicInteger hits) {
        AtomicInteger deleted = new AtomicInteger();
        Predicate<Object> lockDelete = r -> r instanceof DeleteItemRequest d && d.key().containsKey("pk") && "LOCK".equals(d.key().get("pk").s());
        Predicate<Object> lockRead = r -> r instanceof GetItemRequest g && g.key().containsKey("pk") && "LOCK".equals(g.key().get("pk").s());
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteItem") && args != null && args.length == 1 && lockDelete.test(args[0])) {
                        hits.incrementAndGet();
                        deleted.incrementAndGet();
                    }
                    if (method.getName().equals("getItem") && args != null && args.length == 1 && lockRead.test(args[0])
                            && deleted.get() > 0) {
                        throw software.amazon.awssdk.core.exception.SdkClientException.create("simulated read failure");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 해제 뒤 다른 실행이 잠금을 잡았으면 아무것도 풀지 않았다고 보고 종료 2다(계약 3.13 unlock, MINOR-D). */
    @Test
    void unlockSeesAnotherRunTakingTheLockAndExitsSix() {
        String rehearsal = "68";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        lockStore.acquireRunLock("run-mine");
        AtomicInteger hits = new AtomicInteger();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()),
                replaceLockAfterDelete("run-other", hits, names)), out, err,
                split(rehearsal, "unlock", "--owner", "run-mine", "--confirm-process-ended"));
        assertThat(code).as(err.toString()).isEqualTo(IdentityTransferOperator.EXIT_LOCK_HELD_BY_OTHER);
        assertThat(out.toString()).contains("내 잠금은 없다").contains("다른 실행의 것이다").contains("풀지 않는다");
        assertThat(out.toString()).doesNotContain("run-other").doesNotContain("run-mine");
        assertThat(lockStore.lockHolder().owner()).isEqualTo("run-other");
        assertThat(hits.get()).isEqualTo(1);
    }

    /** 해제 뒤 잠금을 읽지 못하면 "확인 불가"로 종료 3이다. 잠금이 있는지 없는지 단정하지 않는다(MINOR-E). */
    @Test
    void unlockThatCannotReadTheLockAfterwardExitsThree() {
        String rehearsal = "69";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        lockStore.acquireRunLock("run-mine");
        AtomicInteger hits = new AtomicInteger();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()),
                unreadableLockAfterDelete(hits)), out, err,
                split(rehearsal, "unlock", "--owner", "run-mine", "--confirm-process-ended"));
        assertThat(code).as(err.toString()).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(err.toString()).contains("확인 불가");
        assertThat(hits.get()).isEqualTo(1);
    }

    /** 되돌리기 뒤 잠금이 다른 실행의 것이면 되돌리기 결과는 완료이고 종료 0이다. 이 되돌리기의 잠금은 이미 없다(MINOR-E). */
    @Test
    void rollbackWhoseLockWasTakenByAnotherRunStillExitsZero() {
        String rehearsal = "70";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        out.reset();
        AtomicInteger hits = new AtomicInteger();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), replaceLockAfterDelete("run-other", hits, stagingNames(rehearsal))), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isZero();
        assertThat(out.toString()).contains("되돌리기 완료").doesNotContain("잠금 남음");
        assertThat(out.toString()).contains("지금 잠금: 다른 실행").contains("이 되돌리기의 결과와 별개다");
    }

    /** 되돌리기 뒤 잠금 상태를 읽지 못하면 "잠금 상태 확인 불가"로 종료 4다(MINOR-E). */
    @Test
    void rollbackWhoseLockCannotBeReadAfterwardExitsFour() {
        String rehearsal = "71";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        out.reset();
        AtomicInteger hits = new AtomicInteger();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), unreadableLockAfterDelete(hits)), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_ROLLBACK_UNLOCK_FAILED);
        assertThat(out.toString()).contains("되돌리기 완료, 잠금 상태 확인 불가");
    }

    /** 잠금이 있으면 점검은 종류와 시각을 보이고 판정하지 않는다. 0을 내지 않는다(MINOR-C). */
    @Test
    void checkRefusesToJudgeWhileALockIsHeld() {
        String rehearsal = "72";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus()).acquireRunLock("run-busy");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), client), out, err,
                split(rehearsal, "check"));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString().split("\n")[0]).startsWith("판정: 잠금이 잡혀 있어 판정하지 않는다");
        assertThat(out.toString()).contains("잠금: 종류").doesNotContain("적재 전 검사 결과").doesNotContain("전환 판정");
    }

    /** 판정 중에 잠금이 잡히면 그 판정은 쓰지 않는다(MINOR-C, 판정 뒤 다시 읽기). */
    @Test
    void checkRefusesWhenALockAppearsWhileJudging() {
        String rehearsal = "73";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        DynamoRunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        AtomicInteger lockReads = new AtomicInteger();
        DynamoDbClient appearing = (DynamoDbClient) Proxy.newProxyInstance(
                IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getItem") && args != null && args.length == 1
                            && args[0] instanceof GetItemRequest g && g.key().containsKey("pk") && "LOCK".equals(g.key().get("pk").s())
                            && lockReads.incrementAndGet() == 2) {
                        lockStore.acquireRunLock("run-late");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), appearing), out, err,
                split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("판정 중에 잡혔다");
    }

    /**
     * 합성 사본 목록은 0건 검사의 결과를 바꾼다. 목록에 있는 계정 상태 행은 잔여로 세지 않고, 목록이 없으면 잔여로 막는다(검수 5번, MINOR-B).
     */
    @Test
    void syntheticCopyListChangesThePreLoadJudgement(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        String rehearsal = "74";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        String copy = "00000000-0000-4000-8000-0000000000aa";
        client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.accountStatus())
                .item(java.util.Map.of("accountId", AttributeValue.builder().s(copy).build(),
                        "accountStatus", AttributeValue.builder().s("ACTIVE").build()))
                .build());
        java.nio.file.Path file = dir.resolve("copies.tsv");
        java.nio.file.Files.writeString(file, "ACCOUNT_STATUS\t" + copy + "\t-\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Source source = new TransferTestFixtures.MemorySource(TransferTestFixtures.sample());
        assertThat(run(new TestDeps(source, client), out, err, split(rehearsal, "check"))).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("적재 전 검사 결과: 적재 불가").contains("STAGING_NOT_EMPTY");
        // MAJOR-1(b): 사본 목록의 계정은 원천 계정이어야 한다. 이 id는 원천에 없으므로 사본 목록으로 판정이 바뀌어도 거절이다.
        // 원천 계정 사본의 긍정 경로는 rehearsalProcedureEndToEnd가 덮는다.
        out.reset();
        assertThat(run(new TestDeps(source, client), out, err, split(rehearsal, "check", "--synthetic-copies", file.toString())))
                .as(err.toString()).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("적재 전 검사 결과: 적재 불가").contains("COPY_NOT_IN_SOURCE");
    }

    /** 체크포인트가 있는 재개에서 점검에 합성 사본을 주면 쓰기 전에 거절한다(MINOR-B). */
    @Test
    void checkRefusesSyntheticCopiesOnResume(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws java.io.IOException {
        String rehearsal = "75";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        java.nio.file.Path file = dir.resolve("copies.tsv");
        java.nio.file.Files.writeString(file, "ACCOUNT_STATUS\t00000000-0000-4000-8000-0000000000aa\t-\n");
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "check", "--synthetic-copies", file.toString()));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("사유 코드 SYNTHETIC_COPIES_ON_RESUME");
    }

    /** 운영 구분의 점검 문구: 검사 통과만 말하고 "적재 가능"이라 하지 않는다(MINOR-A). */
    @Test
    void operatingCheckSaysInspectionPassedNotLoadable() {
        String[] names = {"dev-platform-identity", "dev-platform-account-status", "dev-platform-identity-transfer-run"};
        AttributeDefinition pk = attr("pk");
        client.createTable(CreateTableRequest.builder().tableName(names[0]).attributeDefinitions(pk, attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)).billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(names[1]).attributeDefinitions(attr("accountId"))
                .keySchema(key("accountId", KeyType.HASH)).billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(names[2]).attributeDefinitions(pk, attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)).billingMode(BillingMode.PAY_PER_REQUEST).build());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), client), out, err,
                "check", "--env", "op", "--aws-account", ACCOUNT, "--region", REGION);
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
        assertThat(out.toString()).contains("검사 통과(운영 적재는 7.2 전 불가)").doesNotContain("적재 가능");
    }

    /**
     * 표준 출력, 표준 오류, JDBC 드라이버 로그(JUL)에 비밀 값이 나오지 않는다(NOTE 4). 프로세스 수준에서 잡는다.
     */
    @Test
    void secretsStayOutOfStdoutStderrAndDriverLogs() {
        String sentinelPassword = "SENTINEL-PASSWORD-proc-5b1e";
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("IDENTITY_TRANSFER_SOURCE_JDBC_URL", "jdbc:postgresql://127.0.0.1:1/sentinel-proc-db");
        env.put("IDENTITY_TRANSFER_SOURCE_USER", "sentinel-proc-user");
        env.put("IDENTITY_TRANSFER_SOURCE_PASSWORD", sentinelPassword);
        env.put("IDENTITY_TRANSFER_EMAIL_KEY_ID", "sentinel-proc-key-id");
        env.put("IDENTITY_TRANSFER_EMAIL_KEY", java.util.Base64.getEncoder().encodeToString(new byte[32]));
        IdentityTransferOperator.Deps real = IdentityTransferOperator.awsDeps(env);
        IdentityTransferOperator.Deps deps = new IdentityTransferOperator.Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                return client;
            }

            @Override
            public String arnRegion(String region) {
                return LOCAL_ARN_REGION;
            }

            @Override
            public Source openSource() {
                return real.openSource();
            }

            @Override
            public StatusWritePacer pacer() {
                return StatusWritePacer.unpaced();
            }

            public EmailIndexKeyer keyer() {
                return real.keyer();
            }
        };
        createStagingIdentityTables("76");
        createRunTable("76");
        java.util.List<String> captured = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                captured.add(record.getMessage() + " " + java.util.Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger driverLog = java.util.logging.Logger.getLogger("org.postgresql");
        java.util.logging.Level oldLevel = driverLog.getLevel();
        // 운영 기본 수준(INFO)으로 본다. FINE 이하에서는 드라이버가 접속 URL(호스트·포트·DB 이름)을 남긴다(계약 3.13 한계).
        driverLog.setLevel(java.util.logging.Level.INFO);
        driverLog.addHandler(handler);
        java.io.PrintStream oldOut = System.out;
        java.io.PrintStream oldErr = System.err;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(stdout, true));
        System.setErr(new PrintStream(stderr, true));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code;
        try {
            code = run(deps, out, err, split("76", "check"));
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
            driverLog.removeHandler(handler);
            driverLog.setLevel(oldLevel);
        }
        // 접속이 실패하는 주소라서 종료 3이어야 한다. 그렇지 않으면 원천 접속 경로를 지나지 않은 것이므로 시험이 아무것도 못 본다.
        assertThat(code).as(out + "\n" + err).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        String everything = out + "\n" + err + "\n" + stdout + "\n" + stderr + "\n" + String.join("\n", captured);
        assertThat(everything).doesNotContain(sentinelPassword).doesNotContain("sentinel-proc-db")
                .doesNotContain("sentinel-proc-user").doesNotContain("sentinel-proc-key-id").doesNotContain("127.0.0.1:1");
    }

    /** 원천 접점과 키 접점을 실제로 지나가게 하고, 출력과 예외에 연결 문자열·비밀번호·키 값이 없는지 본다(MINOR-3). */
    @Test
    void secretValuesNeverReachOutputOrErrors() {
        String rehearsal = "47";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        String sentinelPassword = "SENTINEL-PASSWORD-7d1f";
        String sentinelUrl = "jdbc:postgresql://127.0.0.1:1/sentinel-db";
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("IDENTITY_TRANSFER_SOURCE_JDBC_URL", sentinelUrl);
        env.put("IDENTITY_TRANSFER_SOURCE_USER", "sentinel-user");
        env.put("IDENTITY_TRANSFER_SOURCE_PASSWORD", sentinelPassword);
        env.put("IDENTITY_TRANSFER_EMAIL_KEY_ID", "sentinel-key-id");
        // 형식이 맞는 키라서 키 접점을 통과한다. 원천 연결은 닫힌 포트라 실패한다.
        env.put("IDENTITY_TRANSFER_EMAIL_KEY", java.util.Base64.getEncoder().encodeToString(new byte[32]));
        IdentityTransferOperator.Deps real = IdentityTransferOperator.awsDeps(env);
        AtomicInteger openSourceCalls = new AtomicInteger();
        AtomicInteger keyerCalls = new AtomicInteger();
        IdentityTransferOperator.Deps deps = new IdentityTransferOperator.Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                return client;
            }

            @Override
            public String arnRegion(String region) {
                return LOCAL_ARN_REGION;
            }

            @Override
            public Source openSource() {
                openSourceCalls.incrementAndGet();
                return real.openSource();
            }

            @Override
            public StatusWritePacer pacer() {
                return StatusWritePacer.unpaced();
            }

            public EmailIndexKeyer keyer() {
                keyerCalls.incrementAndGet();
                return real.keyer();
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(deps, out, err, split(rehearsal, "check"));
        String all = out.toString() + err.toString();
        // 시험이 실제로 접점에 닿았는지 확인한다. ARN 거절로 빠져나가면 아래 단언이 실패한다.
        assertThat(all).doesNotContain("테이블 ARN");
        assertThat(keyerCalls.get()).isEqualTo(1);
        assertThat(openSourceCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(all).doesNotContain(sentinelPassword).doesNotContain("sentinel-db").doesNotContain("127.0.0.1")
                .doesNotContain("sentinel-user").doesNotContain("sentinel-key-id");
    }

    /** 키 값의 형식이 틀리면 원천을 열기 전에 거절하고, 값을 되풀이하지 않는다(MINOR-3, 키 형식 오류). */
    @Test
    void badEmailKeyFormatRefusesBeforeTheSourceOpens() {
        String rehearsal = "49";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        String sentinelKey = "SENTINEL-NOT-BASE64!!";
        java.util.Map<String, String> env = new java.util.HashMap<>();
        env.put("IDENTITY_TRANSFER_SOURCE_JDBC_URL", "jdbc:postgresql://127.0.0.1:1/sentinel-db");
        env.put("IDENTITY_TRANSFER_SOURCE_USER", "sentinel-user");
        env.put("IDENTITY_TRANSFER_SOURCE_PASSWORD", "sentinel-password");
        env.put("IDENTITY_TRANSFER_EMAIL_KEY_ID", "sentinel-key-id");
        env.put("IDENTITY_TRANSFER_EMAIL_KEY", sentinelKey);
        IdentityTransferOperator.Deps real = IdentityTransferOperator.awsDeps(env);
        AtomicInteger openSourceCalls = new AtomicInteger();
        IdentityTransferOperator.Deps deps = new IdentityTransferOperator.Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                return client;
            }

            @Override
            public String arnRegion(String region) {
                return LOCAL_ARN_REGION;
            }

            @Override
            public Source openSource() {
                openSourceCalls.incrementAndGet();
                return real.openSource();
            }

            @Override
            public StatusWritePacer pacer() {
                return StatusWritePacer.unpaced();
            }

            public EmailIndexKeyer keyer() {
                return real.keyer();
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(deps, out, err, split(rehearsal, "check"));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(openSourceCalls.get()).isZero();
        assertThat(err.toString()).contains("base64");
        assertThat(out.toString() + err.toString()).doesNotContain(sentinelKey).doesNotContain("SENTINEL");
    }

    /** 진행 기록 테이블이 없으면 점검은 두 판정을 판정 불가로 쓰고 0을 내지 않는다. 재비교는 테이블 없이 실행되고 쓰지 않는다(MINOR-2, MINOR-1). */
    @Test
    void checkAndRecompareRunWithoutTheRunStoreTable() {
        String rehearsal = "48";
        createStagingIdentityTables(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int check = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "check"));
        assertThat(check).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString().split("\n")[0]).startsWith("판정: 적재 전 검사와 전환 판정 모두 판정 불가");
        assertThat(out.toString()).contains("적재 전 검사: 판정 불가").contains("전환 판정: 판정 불가");

        out.reset();
        int recompare = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "recompare"));
        assertThat(recompare).as(err.toString()).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("재비교 미완료");
        assertThat(err.toString()).doesNotContain("테이블이 없다");
        assertThat(client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count()).isZero();
    }

    /** 진행 기록 테이블이 없으면 적재, 되돌리기, 잠금 풀기는 쓰기 전에 거절한다(MINOR-2: 나머지 점검은 약해지지 않는다). */
    @Test
    void loadRollbackAndUnlockStillRefuseWithoutTheRunStoreTable() {
        String rehearsal = "50";
        createStagingIdentityTables(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("테이블이 없다");
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", "run-x", "--confirm-rollback")))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "unlock", "--owner", "run-x", "--confirm-process-ended")))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count()).isZero();
    }

    /** 점검 판정: 체크포인트가 없으면 적재 전 검사를 낸다. 빈 준비용은 통과(0)하고, 남은 행이 있으면 사유 코드와 함께 1을 낸다. 쓰기는 0건이다(MINOR-1). */
    @Test
    void checkBeforeLoadJudgesPreLoadWithReasonCodes() {
        String rehearsal = "51";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "check")))
                .as(err.toString()).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
        assertThat(out.toString().split("\n")[0]).startsWith("판정: 적재 전 검사(체크포인트 없음");
        assertThat(out.toString()).contains("적재 전 검사 결과: 적재 가능").contains("사유 코드: 없음");
        assertThat(client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count()).isZero();

        client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.identity())
                .item(java.util.Map.of("pk", AttributeValue.builder().s("LEFTOVER#x").build(),
                        "sk", AttributeValue.builder().s("PROFILE").build()))
                .build());
        out.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err, split(rehearsal, "check")))
                .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("적재 전 검사 결과: 적재 불가").contains("STAGING_NOT_EMPTY");
    }

    /** 합성 사본 목록은 재개에서 거절된다. 쓰기 전 거절이므로 대상에는 아무것도 더해지지 않는다(MINOR-5, MINOR-6). */
    @Test
    void syntheticCopiesOnResumeIsRefusedBeforeAnyWrite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        String rehearsal = "52";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int interrupted = run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"));
        assertThat(interrupted).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        long before = client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count();

        java.nio.file.Path copies = dir.resolve("copies.tsv");
        java.nio.file.Files.writeString(copies, "ACCOUNT_STATUS\t00000000-0000-4000-8000-000000000001\t-\n");
        out.reset();
        err.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write", "--synthetic-copies", copies.toString()));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("사유 코드 SYNTHETIC_COPIES_ON_RESUME");
        assertThat(client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                .tableName(names.identity()).build()).count()).isEqualTo(before);
    }

    /** 되돌리기가 끝나지 않았는데 잠금 해제도 실패하면 종료 코드 5다. 완료라고 쓰지 않는다(MINOR-4). */
    @Test
    void rollbackThatDoesNotCompleteAndLeavesTheLockExitsFive() {
        String rehearsal = "53";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        Snapshot reduced = new Snapshot(source.accounts().stream()
                .filter(a -> !a.id().equals(TransferTestFixtures.CAROL)).toList(),
                source.credentials(), source.externals());
        AtomicInteger unlockHits = new AtomicInteger();
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(reduced), lockDeleteBroken(false, unlockHits)), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_ROLLBACK_INCOMPLETE_LOCKED);
        assertThat(out.toString()).contains("되돌리기 미완료, 잠금 남음").doesNotContain("되돌리기 완료");
        assertThat(unlockHits.get()).isEqualTo(1);
    }

    /** 되돌리기가 끝났는데 잠금 행이 지워지지 않았으면(해제 명령이 조용히 실패) 0이 아니라 4다(NOTE 1, 되돌리기 경로). */
    @Test
    void silentLockDeleteAfterRollbackIsNotReportedAsReleased() {
        String rehearsal = "54";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        AtomicInteger hits = new AtomicInteger();
        out.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), lockDeleteBroken(true, hits)), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_ROLLBACK_UNLOCK_FAILED);
        assertThat(out.toString()).contains("되돌리기 완료, 잠금 남음");
        assertThat(hits.get()).isEqualTo(1);
    }

    /** 잠금 풀기 뒤 잠금이 그대로 남아 있으면 0이 아니라 3이다(NOTE 1, 잠금 풀기 명령). */
    @Test
    void silentUnlockIsNotReportedAsReleased() {
        String rehearsal = "55";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = IdentityTransferOperator.namesFor(IdentityTransferOperator.Env.STAGING, rehearsal);
        IdentityTransferPorts.RunStore lockStore = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        lockStore.acquireRunLock("run-stuck");
        AtomicInteger hits = new AtomicInteger();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), lockDeleteBroken(true, hits)),
                out, err, split(rehearsal, "unlock", "--owner", "run-stuck", "--confirm-process-ended"));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(err.toString()).contains("내 잠금이 남아 있다");
        assertThat(hits.get()).isEqualTo(1);
        assertThat(lockStore.lockHolder().owner()).isEqualTo("run-stuck");
    }

    /** 잠금 행 삭제를 실패시키거나(silent=false) 아무것도 지우지 않고 성공처럼 돌려준다(silent=true). */
    static DynamoDbClient lockDeleteBroken(boolean silent, AtomicInteger hits) {
        Predicate<Object> lockDelete = r -> r instanceof DeleteItemRequest d
                && d.key().containsKey("pk") && "LOCK".equals(d.key().get("pk").s());
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteItem") && args != null && args.length == 1 && lockDelete.test(args[0])) {
                        hits.incrementAndGet();
                        if (silent) {
                            return software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse.builder().build();
                        }
                        throw software.amazon.awssdk.core.exception.SdkClientException.create("simulated");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /**
     * 준비용 첫 적재에서 합성 사본 목록을 주면 목록을 읽어 적재가 끝난다. 시험은 형식이 맞는 한 줄을 준다(MINOR-6).
     */
    @Test
    void firstLoadRefusesASyntheticCopyListNamingAnAccountOutsideTheSource(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        String rehearsal = "56";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        java.nio.file.Path copies = dir.resolve("copies.tsv");
        java.nio.file.Files.writeString(copies, "ACCOUNT_STATUS\t00000000-0000-4000-8000-000000000001\t-\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), client), out, err,
                split(rehearsal, "load", "--confirm-write", "--synthetic-copies", copies.toString()));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(out.toString() + err).contains("COPY_NOT_IN_SOURCE");
        assertThat(runStoreItem(stagingNames(rehearsal), "HEAD")).isEmpty();
    }

    /** 엔드포인트는 빌더에 고정한다. 여기서 본 값은 awsDeps에 넘긴 맵이 아니라 빌더가 만든 클라이언트 설정이다(NOTE 2). */
    @Test
    void dynamoEndpointIsSetInTheBuilderNotReadFromTheEnvironmentMap() {
        IdentityTransferOperator.Deps deps = IdentityTransferOperator.awsDeps(java.util.Map.of(
                "AWS_ENDPOINT_URL", "http://127.0.0.1:1", "AWS_ENDPOINT_URL_DYNAMODB", "http://127.0.0.1:1"));
        try (DynamoDbClient pinned = deps.dynamo(REGION)) {
            assertThat(pinned.serviceClientConfiguration().endpointOverride())
                    .isEqualTo(Optional.of(URI.create("https://dynamodb." + REGION + ".amazonaws.com")));
        }
    }

    static long countSourceAccounts(PostgresSourceFixture pg) throws java.sql.SQLException {
        try (java.sql.Connection c = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery("SELECT count(*) FROM identity.platform_accounts")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 원천 DB를 명령에 연결하는 접점. 실행마다 새 원천 연결을 연다(운영 실행과 같은 방식). */
    static Deps pgDeps(PostgresSourceFixture pg, DynamoDbClient dynamo) {
        return pgDeps(pg, dynamo, pg.user(), pg.password().toCharArray());
    }

    /** 원천 접속 사용자를 고르는 형태. 읽기 전용 역할 시험이 쓴다. */
    static Deps pgDeps(PostgresSourceFixture pg, DynamoDbClient dynamo, String sourceUser, char[] sourcePassword) {
        return new Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                return dynamo;
            }

            @Override
            public String arnRegion(String region) {
                return LOCAL_ARN_REGION;
            }

            @Override
            public Source openSource() {
                return JdbcIdentitySource.open(sourceConfig(), pg.profile());
            }

            private com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration sourceConfig() {
                return new com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration("probe-source",
                        com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel.SourceKind.TARGET_IDENTITY,
                        pg.url(RehearsalSourceGuard.SOURCE_DB), sourceUser, sourcePassword.clone());
            }

            @Override
            public StatusWritePacer pacer() {
                return StatusWritePacer.unpaced();
            }

            public EmailIndexKeyer keyer() {
                return TransferTestFixtures.KEYER;
            }

            @Override
            public RehearsalSourceGuard.Endpoint sourceEndpoint() {
                return new RehearsalSourceGuard.Endpoint(pg.url(RehearsalSourceGuard.SOURCE_DB), sourceUser,
                        sourcePassword.clone());
            }

            @Override
            public void verifySourceServer() {
                RehearsalSourceGuard.verifyServer(sourceEndpoint(), false);
            }
        };
    }

    static final String READER_ROLE = "rr565_reader_test";
    static final String READER_PASSWORD = "rr565-reader-test-only";

    /** 이름이 고정된 시험용 읽기 전용 역할에 identity 스키마의 SELECT·USAGE만 준다. 권한 목록은 인자로 받는다. */
    static void grantReader(PostgresSourceFixture pg, List<String> selectTables) throws java.sql.SQLException {
        try (java.sql.Connection admin = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement st = admin.createStatement()) {
            st.execute("DROP OWNED BY " + READER_ROLE + " CASCADE");
            st.execute("REVOKE ALL ON SCHEMA identity FROM " + READER_ROLE);
            for (String t : IdentityDatabaseSchema.TABLES) {
                st.execute("REVOKE ALL ON identity." + t + " FROM " + READER_ROLE);
            }
            st.execute("REVOKE ALL ON identity.flyway_schema_history FROM " + READER_ROLE);
            st.execute("GRANT USAGE ON SCHEMA identity TO " + READER_ROLE);
            for (String t : selectTables) {
                st.execute("GRANT SELECT ON identity." + t + " TO " + READER_ROLE);
            }
        }
    }

    static void createReaderRole(PostgresSourceFixture pg) throws java.sql.SQLException {
        try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement st = admin.createStatement()) {
            st.execute("DROP ROLE IF EXISTS " + READER_ROLE);
            st.execute("CREATE ROLE " + READER_ROLE + " LOGIN PASSWORD '" + READER_PASSWORD + "'");
        }
        try (java.sql.Connection admin = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement st = admin.createStatement()) {
            st.execute("GRANT CONNECT ON DATABASE " + RehearsalSourceGuard.SOURCE_DB + " TO " + READER_ROLE);
        }
    }

    static void dropReaderRole(PostgresSourceFixture pg) throws java.sql.SQLException {
        try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement st = admin.createStatement()) {
            st.execute("DROP ROLE IF EXISTS " + READER_ROLE);
        }
    }

    /** 원천 계정 앞 COPY_ACCOUNTS개의 기대 사본 행. 같은 변환기로 독립적으로 만든다. */
    static Map<String, Map<String, AttributeValue>> expectedCopies() {
        Snapshot all = RehearsalSourcePrep.synthetic();
        List<IdentityMigrationModel.AccountRow> first = all.accounts().stream()
                .sorted(java.util.Comparator.comparing(a -> a.id().toString()))
                .limit(RehearsalSourcePrep.COPY_ACCOUNTS).toList();
        List<IdentityMigrationModel.CredentialRow> creds = all.credentials().stream()
                .filter(c -> first.stream().anyMatch(a -> a.id().equals(c.accountId()))).toList();
        Snapshot firstPage = new Snapshot(first, creds, List.of());
        Map<String, Map<String, AttributeValue>> out = new java.util.TreeMap<>();
        for (MigratedItem item : new IdentityItemConverter(TransferTestFixtures.KEYER).convert(firstPage).items()) {
            if (item.table() == Table.ACCOUNT_STATUS) {
                out.put(item.pk(), DynamoIdentityTransferTarget.statusRowOf(item));
            }
        }
        return out;
    }

    /**
     * 연습 절차 3~9, 11~12를 명령과 준비 도구로만 수행한다(설계 6단계). 6단계는 중간에 끊는다.
     * 되돌리기 뒤에는 사본 행 수가 같고 다섯 값이 넣은 값과 같아야 한다.
     */
    @Test
    void rehearsalProcedureEndToEnd(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String rehearsal = "80";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            // 시험이 빈 원천 DB를 만든다(이름이 있으면 실패한다). 만들기 전에 접속한 서버를 먼저 확인한다.
            RehearsalSourceGuard.verifyServer(new RehearsalSourceGuard.Endpoint(pg.url("postgres"), pg.user(),
                    pg.password().toCharArray()), false);
            try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement s = admin.createStatement()) {
                s.execute("CREATE DATABASE " + RehearsalSourceGuard.SOURCE_DB);
            }
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                // 3: 원천 Migration과 합성 데이터(운영자 명령 rehearsal-source)
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-source", "--confirm-rehearsal")))
                        .as(err.toString() + out).isZero();
                assertThat(countSourceAccounts(pg)).isEqualTo(RehearsalSourcePrep.ACCOUNTS);

                // 4: 상태와 점검. 진행 기록·잠금 없음, 적재 가능, 종료 0
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "status"))).as(err.toString()).isZero();
                assertThat(out.toString()).contains("실행 ID 0개").contains("체크포인트: 없음").contains("잠금: 없음");
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check"))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("적재 전 검사 결과: 적재 가능");

                // 5: 사본 행과 키 목록 파일
                // 5: 사본 행과 키 목록(운영자 명령 rehearsal-copies, 목록은 새 파일에만 쓴다)
                java.nio.file.Path keyFile = dir.resolve("copies.tsv");
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).as(err.toString() + out).isZero();
                Map<String, Map<String, AttributeValue>> inserted = expectedCopies();
                assertThat(java.nio.file.Files.readAllLines(keyFile)).hasSize(RehearsalSourcePrep.COPY_ACCOUNTS);

                // 6: 사본 목록과 함께 적재하고 두 번째 쓰기에서 끊는다. 실행 ID가 나오고 종료는 3이다.
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, failingWriteClient(2)), out, err,
                        split(rehearsal, "load", "--confirm-write", "--synthetic-copies", keyFile.toString())))
                        .as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
                List<String> firstRun = runIdsFrom(out.toString());
                assertThat(firstRun).hasSize(1);

                // 7: 프로세스가 끝난 것을 확인하고 잠금을 푼다. 예외로 끝난 실행은 스스로 잠금을 풀므로, 끊긴 프로세스가 남긴 잠금을
                // 같은 실행 ID로 다시 잡아 둔다(실제 강제 종료는 잠금을 남긴다).
                new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus()).acquireRunLock(firstRun.get(0));
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "unlock", "--owner", firstRun.get(0),
                        "--confirm-process-ended"))).as(err.toString()).isZero();

                // 8: 사본 목록 없이 이어서 적재한다. 새 실행 ID다
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write")))
                        .as(err.toString() + out).isZero();
                List<String> secondRun = runIdsFrom(out.toString());
                assertThat(secondRun).hasSize(1);
                assertThat(secondRun.get(0)).isNotEqualTo(firstRun.get(0));

                // 9: 점검과 전체 재비교. 둘 다 종료 0
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check"))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("전환 판정: 4.4 첫 조건 통과");
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare"))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("재비교 완료(일치)");
                // 9b: 역변환 비교(M5). 대상을 역변환해 원천과 맞고, 아무것도 쓰지 않는다
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare"))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("판정: 일치").contains("빠진 행 0건, 남는 행 0건");

                // 11: 두 실행을 함께 되돌린다
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rollback",
                        "--run-ids", firstRun.get(0) + "," + secondRun.get(0), "--confirm-rollback")))
                        .as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("되돌리기 완료");

                // 12: 도구 밖에서 세기. identity는 0건, 사본 행은 수가 같고 다섯 값이 넣은 값 그대로다
                assertThat(client.scan(ScanRequest.builder().tableName(names.identity()).build()).count()).isZero();
                List<Map<String, AttributeValue>> copies = client.scan(ScanRequest.builder()
                        .tableName(names.accountStatus()).build()).items();
                assertThat(copies).hasSize(RehearsalSourcePrep.COPY_ACCOUNTS);
                for (Map<String, AttributeValue> row : copies) {
                    Map<String, AttributeValue> want = inserted.get(row.get("accountId").s());
                    assertThat(want).as("사본 행 키").isNotNull();
                    for (String attr : List.of("version", "accountStatus", "devAiAccess", "revokedAfter", "mcpRevokedAfter")) {
                        assertThat(row.get(attr)).as(attr).isEqualTo(want.get(attr));
                    }
                }
            } finally {
                try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement s = admin.createStatement()) {
                    s.execute("DROP DATABASE IF EXISTS " + RehearsalSourceGuard.SOURCE_DB + " WITH (FORCE)");
                }
            }
        }
    }

    /** 원천 읽기 한 번 뒤에 훅을 한 번 실행하는 원천 래퍼. 판정 도중 다른 실행이 체크포인트를 바꾸는 상황을 만든다. */
    static Source hookedOnceAtFirstRead(Source delegate, Runnable beforeFirstRead) {
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        return (Source) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {Source.class}, (proxy, method, args) -> {
                    if (method.getName().equals("readPage") && fired.compareAndSet(false, true)) {
                        beforeFirstRead.run();
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 체크포인트를 같은 내용으로 바꿔 쓰기 전 상태를 흉내 낸다(처리 수만 바꾼다). */
    static void bumpCheckpointProcessed(DynamoRunStore store, IdentityTransferPorts.Checkpoint saved, String targetId) {
        store.save(new IdentityTransferPorts.Checkpoint(saved.lastAccountId(), saved.processed() + 1, saved.toolVersion(),
                saved.counts(), saved.sourceId(), targetId, saved.runIds()));
    }

    /** MINOR-1: 체크포인트가 있던 점검. 판정 도중 체크포인트가 바뀌면 0을 내지 않는다. */
    @Test
    void checkDoesNotJudgeWhenTheCheckpointChangesDuringJudgement() {
        String rehearsal = "77";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), failingWriteClient(2)), out, err,
                split(rehearsal, "load", "--confirm-write"))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        IdentityTransferPorts.Checkpoint saved = store.load().orElseThrow();
        out.reset();
        Source hooked = hookedOnceAtFirstRead(new TransferTestFixtures.MemorySource(source),
                () -> bumpCheckpointProcessed(store, saved, saved.targetId()));
        int code = run(new TestDeps(hooked, client), out, err, split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("체크포인트: 판정 중에 바뀌었다").doesNotContain("전환 판정: 4.4 첫 조건 통과");
    }

    /** MINOR-1: 체크포인트가 없던 점검. 판정 도중 다른 실행이 체크포인트를 쓰면 적재 가능이라고 하지 않는다. */
    @Test
    void preLoadCheckDoesNotSayLoadableWhenACheckpointAppearsDuringJudgement() {
        String rehearsal = "78";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Source hooked = hookedOnceAtFirstRead(new TransferTestFixtures.MemorySource(source), () -> store.save(
                new IdentityTransferPorts.Checkpoint("", 0L, "late-writer", java.util.Map.of(), null, null, null)));
        int code = run(new TestDeps(hooked, client), out, err, split(rehearsal, "check"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("체크포인트: 판정 중에 바뀌었다").doesNotContain("적재 가능").doesNotContain("검사 통과");
    }

    /**
     * MINOR-4: 되돌리기 전에 체크포인트 대상이 다르면 쓰기 전 거절(종료 2)이고, 아무것도 지우지 않는다.
     */
    @Test
    void rollbackRefusesABeforeResetTargetMismatchWithExitTwoAndDeletesNothing() {
        String rehearsal = "79";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).isZero();
        List<String> ids = runIdsFrom(out.toString());
        DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        IdentityTransferPorts.Checkpoint saved = store.load().orElseThrow();
        store.save(new IdentityTransferPorts.Checkpoint(saved.lastAccountId(), saved.processed(), saved.toolVersion(),
                saved.counts(), saved.sourceId(), "another-target", saved.runIds()));
        int before = (int) client.scan(ScanRequest.builder().tableName(names.identity()).build()).count();
        out.reset();
        err.reset();
        int code = run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", String.join(",", ids), "--confirm-rollback"));
        assertThat(code).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("ROLLBACK_TARGET_MISMATCH");
        assertThat((int) client.scan(ScanRequest.builder().tableName(names.identity()).build()).count()).isEqualTo(before);
        assertThat(store.lockHolder()).isNull();
    }

    /** 쓰기 실패를 n번째 항목 넣기에서 일으킨다(사본 행 넣기의 중간 중단 흉내). */
    static DynamoDbClient failingPutClient(int nth) {
        AtomicInteger puts = new AtomicInteger();
        return (DynamoDbClient) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("putItem") && puts.incrementAndGet() == nth) {
                        throw software.amazon.awssdk.core.exception.SdkClientException.create("simulated put failure");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 원천 DB를 명령의 대상으로 만든다(시험이 만들고, 만들기 전에 서버를 확인한다). */
    static void createSourceWithRehearsalCommand(PostgresSourceFixture pg, String rehearsal) throws java.sql.SQLException {
        RehearsalSourceGuard.verifyServer(new RehearsalSourceGuard.Endpoint(pg.url("postgres"), pg.user(),
                pg.password().toCharArray()), false);
        try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement s = admin.createStatement()) {
            s.execute("CREATE DATABASE " + RehearsalSourceGuard.SOURCE_DB);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-source", "--confirm-rehearsal")))
                .as(err.toString() + out).isZero();
    }

    static void dropSourceDatabase(PostgresSourceFixture pg) throws java.sql.SQLException {
        try (java.sql.Connection admin = pg.admin("postgres"); java.sql.Statement s = admin.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + RehearsalSourceGuard.SOURCE_DB + " WITH (FORCE)");
        }
    }

    static int stagingStatusCount(IdentityTransferOperator.Names names) {
        return (int) client.scan(ScanRequest.builder().tableName(names.accountStatus()).build()).count();
    }

    /** 사본 행 넣기: 목록 파일이 이미 있으면 아무것도 넣지 않고 거절한다. */
    @Test
    void copiesRefuseAnExistingListFileBeforeAnyWrite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "81";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        java.nio.file.Path existing = dir.resolve("already.tsv");
        java.nio.file.Files.writeString(existing, "keep me\n");
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", existing.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("덮어쓰지 않는다");
                assertThat(stagingStatusCount(names)).isZero();
                assertThat(java.nio.file.Files.readString(existing)).isEqualTo("keep me\n");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 체크포인트나 잠금이 있으면 사본 행을 넣지 않는다. */
    @Test
    void copiesRefuseWhileACheckpointOrALockIsPresent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "82";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                store.acquireRunLock("run-busy");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path file = dir.resolve("locked.tsv");
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", file.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("잠금이 잡혀");
                assertThat(java.nio.file.Files.exists(file)).isFalse();
                store.releaseRunLock("run-busy");
                store.save(new IdentityTransferPorts.Checkpoint("", 0L, "tool", java.util.Map.of(), null, null, null));
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", file.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("체크포인트가 있다");
                assertThat(stagingStatusCount(names)).isZero();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 같은 계정에 다른 값의 행이 있으면 덮어쓰지 않고 거절한다. 처음 행이면 아무것도 쓰지 않은 것이다. */
    @Test
    void copiesRefuseAConflictingRowWithoutOverwritingIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "83";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        String first = expectedCopies().keySet().iterator().next();
        client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.accountStatus())
                .item(java.util.Map.of("accountId", AttributeValue.builder().s(first).build(),
                        "accountStatus", AttributeValue.builder().s("CONFLICT").build()))
                .build());
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path file = dir.resolve("conflict.tsv");
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", file.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("다른 값으로 있다").contains("덮어쓰지 않았다");
                assertThat(client.getItem(software.amazon.awssdk.services.dynamodb.model.GetItemRequest.builder()
                        .tableName(names.accountStatus()).key(java.util.Map.of("accountId", AttributeValue.builder().s(first).build()))
                        .build()).item().get("accountStatus").s()).isEqualTo("CONFLICT");
                assertThat(stagingStatusCount(names)).isEqualTo(1);
                assertThat(java.nio.file.Files.exists(file)).isFalse();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 중간 실패 뒤 같은 명령을 다시 실행하면 같은 값의 행은 넣은 것으로 보고 이어 간다. 목록은 그때 새로 쓰고, 권한은 본인만이다.
     */
    @Test
    void copiesRerunAfterAnInterruptedPutContinuesAndWritesOwnerOnlyList(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "84";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                java.nio.file.Path file = dir.resolve("resume.tsv");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, failingPutClient(10)), out, err, split(rehearsal, "rehearsal-copies",
                        "--confirm-rehearsal", "--out", file.toString()))).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
                assertThat(stagingStatusCount(names)).isEqualTo(9);
                assertThat(java.nio.file.Files.exists(file)).isFalse();

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", file.toString()))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("이미 같은 값인 9건").contains("새로 넣은 21건");
                assertThat(stagingStatusCount(names)).isEqualTo(RehearsalSourcePrep.COPY_ACCOUNTS);
                assertThat(java.nio.file.Files.readAllLines(file)).hasSize(RehearsalSourcePrep.COPY_ACCOUNTS);
                assertThat(java.nio.file.Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
                // 넣은 행의 다섯 값은 변환 결과와 같다.
                for (java.util.Map.Entry<String, java.util.Map<String, AttributeValue>> want : expectedCopies().entrySet()) {
                    java.util.Map<String, AttributeValue> got = client.getItem(
                            software.amazon.awssdk.services.dynamodb.model.GetItemRequest.builder().tableName(names.accountStatus())
                                    .key(java.util.Map.of("accountId", AttributeValue.builder().s(want.getKey()).build())).build())
                            .item();
                    assertThat(got.get("accountStatus")).isEqualTo(want.getValue().get("accountStatus"));
                    assertThat(got.get("version")).isEqualTo(want.getValue().get("version"));
                }
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 원천이 Aurora 표시를 보이면 적재는 쓰기 전에 거절한다(준비용 적재에도 같은 서버 확인). */
    @Test
    void loadRefusesASourceThatShowsAnAuroraMarkerBeforeWriting() throws Exception {
        String rehearsal = "85";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                try (java.sql.Connection c = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement s = c.createStatement()) {
                    s.execute("CREATE FUNCTION public.aurora_version() RETURNS integer LANGUAGE sql AS 'SELECT 1'");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write")))
                        .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("Aurora 표시");
                assertThat(client.scan(ScanRequest.builder().tableName(names.identity()).build()).count()).isZero();
                assertThat(stagingStatusCount(names)).isZero();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 이관이 쓴 행(xferRunId 표식)은 같은 값이어도 사본 행으로 세지 않는다. 거절하고 덮어쓰지 않는다. */
    @Test
    void copiesRefuseARowWrittenByTransferEvenWhenValuesMatch(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "86";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        Map.Entry<String, Map<String, AttributeValue>> first = expectedCopies().entrySet().iterator().next();
        Map<String, AttributeValue> marked = new java.util.HashMap<>(first.getValue());
        marked.put("xferRunId", AttributeValue.builder().s("run-from-load").build());
        client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder()
                .tableName(names.accountStatus()).item(marked).build());
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path file = dir.resolve("marked.tsv");
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", file.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("다른 값으로 있다");
                assertThat(stagingStatusCount(names)).isEqualTo(1);
                assertThat(java.nio.file.Files.exists(file)).isFalse();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 읽기 전용 역할(identity 스키마 USAGE, 표 7개와 이력 표 SELECT)로 check·load·recompare가 통과하는지 보고,
     * 표 3개만 주면 구조 확인이 거절되는지 본다.
     */
    @Test
    void readOnlyRoleRunsCheckLoadAndRecompareButThreeTablesAreRefused() throws Exception {
        String rehearsal = "88";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                createReaderRole(pg);
                List<String> seven = IdentityDatabaseSchema.TABLES;
                List<String> all = new java.util.ArrayList<>(seven);
                all.add("flyway_schema_history");
                grantReader(pg, all);
                Deps reader = pgDeps(pg, client, READER_ROLE, READER_PASSWORD.toCharArray());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(reader, out, err, split(rehearsal, "check"))).as(err.toString() + out).isZero();
                assertThat(run(reader, out, err, split(rehearsal, "load", "--confirm-write"))).as(err.toString() + out).isZero();
                assertThat(run(reader, out, err, split(rehearsal, "recompare"))).as(err.toString() + out).isZero();

                // 표 3개만 준 역할: 구조 확인이 거절해야 한다(쓰기 0건)
                grantReader(pg, List.of("refresh_token", "product_clients", "flyway_schema_history"));
                out.reset();
                err.reset();
                int code = run(reader, out, err, split(rehearsal, "check"));
                assertThat(code).as("표 3개 역할의 check 종료 코드(" + err + out + ")").isNotZero();
                assertThat(err.toString() + out).doesNotContain(READER_PASSWORD);
            } finally {
                dropSourceDatabase(pg);
                dropReaderRole(pg);
            }
        }
    }

    /** 역변환 비교 시험용: 준비용 원천을 만들고 사본 없이 적재한 뒤 적재 결과의 연습 표 이름을 돌려준다. */
    private static void loadedStaging(PostgresSourceFixture pg, String rehearsal, DynamoDbClient dynamo) throws Exception {
        createSourceWithRehearsalCommand(pg, rehearsal);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(pgDeps(pg, dynamo), out, err, split(rehearsal, "load", "--confirm-write")))
                .as(err.toString() + out).isZero();
    }

    private static long countStagingItems(IdentityTransferOperator.Names names) {
        return client.scan(ScanRequest.builder().tableName(names.identity()).build()).count()
                + client.scan(ScanRequest.builder().tableName(names.accountStatus()).build()).count();
    }

    /** 계정 상태 표의 첫 항목 키. 시험이 값을 고칠 대상을 고른다. */
    private static String firstStatusAccountId(IdentityTransferOperator.Names names) {
        return client.scan(ScanRequest.builder().tableName(names.accountStatus()).build()).items().get(0)
                .get("accountId").s();
    }

    /** 적재 뒤 역변환 비교는 일치로 답하고, 아무것도 쓰지 않으며, 회원 값을 출력하지 않는다. */
    @Test
    void reverseCompareIsCleanAfterLoadAndWritesNothing() throws Exception {
        String rehearsal = "91";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                long before = countStagingItems(names);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("판정: 일치").contains("빠진 행 0건, 남는 행 0건").contains("값 차이 0건");
                assertThat(out.toString()).contains("갱신 시각 차이 0건").doesNotContain("@example.test").doesNotContain("$2a$");
                assertThat(countStagingItems(names)).isEqualTo(before);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 값 하나를 바꾸면 값 차이 1건(버전)으로 잡고 일치로 답하지 않는다. */
    @Test
    void reverseCompareCountsOneChangedValueAsNotMatching() throws Exception {
        String rehearsal = "92";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                String id = firstStatusAccountId(names);
                client.updateItem(UpdateItemRequest.builder().tableName(names.accountStatus())
                        .key(Map.of("accountId", AttributeValue.builder().s(id).build()))
                        .updateExpression("SET #v = :v").expressionAttributeNames(Map.of("#v", "version"))
                        .expressionAttributeValues(Map.of(":v", AttributeValue.builder().n("999999").build())).build());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("값 차이 1건").contains("버전=1").contains("판정: 차이 있음");
                assertThat(out.toString()).doesNotContain(id);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 대상 상태 행이 빠지면 빠진 행 1건이고 판정은 차이다. */
    @Test
    void reverseCompareCountsAMissingTargetRow() throws Exception {
        String rehearsal = "93";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                String id = firstStatusAccountId(names);
                client.deleteItem(DeleteItemRequest.builder().tableName(names.accountStatus())
                        .key(Map.of("accountId", AttributeValue.builder().s(id).build())).build());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("빠진 행 1건, 남는 행 0건").contains("역변환 문제");
                assertThat(out.toString()).contains("판정: 차이 있음");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 원천에서 계정을 지우면 대상에만 남는 행 1건이고 판정은 차이다. */
    @Test
    void reverseCompareCountsAnExtraTargetRow() throws Exception {
        String rehearsal = "94";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                try (java.sql.Connection c = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement st = c.createStatement()) {
                    java.sql.ResultSet rs = st.executeQuery("SELECT id::text FROM identity.platform_accounts ORDER BY id LIMIT 1");
                    rs.next();
                    String id = rs.getString(1);
                    st.execute("DELETE FROM identity.password_credentials WHERE account_id = '" + id + "'");
                    st.execute("DELETE FROM identity.platform_accounts WHERE id = '" + id + "'");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("빠진 행 0건, 남는 행 1건");
                assertThat(out.toString()).contains("판정: 차이 있음");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 갱신 시각의 초 속성과 마이크로초 속성이 어긋나면 역변환이 TIME_MISMATCH로 그 계정을 뺀다.
     * 일치로 답하지 않는다. 갱신 시각만 다른 경우의 따로 세기는 ReverseComparisonTest가 본다.
     */
    @Test
    void reverseCompareDoesNotMatchATimeMismatchAndReportsIt() throws Exception {
        String rehearsal = "95";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                String id = firstStatusAccountId(names);
                client.updateItem(UpdateItemRequest.builder().tableName(names.accountStatus())
                        .key(Map.of("accountId", AttributeValue.builder().s(id).build()))
                        .updateExpression("SET updatedAtMicros = :u")
                        .expressionAttributeValues(Map.of(":u", AttributeValue.builder().n("1700000000000001").build())).build());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("역변환 문제").contains("TIME_MISMATCH");
                assertThat(out.toString()).contains("판정: 차이 있음");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 적재 기록(체크포인트)이 없으면 일치로 답하지 않는다. */
    @Test
    void reverseCompareDoesNotAnswerMatchWithoutACheckpoint() throws Exception {
        String rehearsal = "96";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("체크포인트가 없다").doesNotContain("판정: 일치");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 읽는 동안 진행 기록(체크포인트)이 바뀌면 일치로 답하지 않는다. 원천 읽기 도중에 체크포인트를 바꾼다. */
    @Test
    void reverseCompareDoesNotMatchWhenTheRunRecordChangesWhileReading() throws Exception {
        String rehearsal = "97";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                IdentityTransferPorts.Checkpoint saved = store.load().orElseThrow();
                Deps base = pgDeps(pg, client);
                Deps hooked = (Deps) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                        new Class<?>[] {Deps.class}, (proxy, method, args) -> {
                            if (method.getName().equals("openSource")) {
                                return hookedOnceAtFirstRead((Source) method.invoke(base, args),
                                        () -> bumpCheckpointProcessed(store, saved, saved.targetId()));
                            }
                            try {
                                return method.invoke(base, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(hooked, out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("진행 기록이 바뀌었다").doesNotContain("판정: 일치");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 역변환 비교를 실행하되 원천을 처음 읽을 때 hook을 한 번 실행한다(읽기 도중 진행 기록 변화 시험용). */
    private static int reverseCompareWithHookAtFirstRead(PostgresSourceFixture pg, String rehearsal, Runnable hook,
                                                         ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        Deps base = pgDeps(pg, client);
        Deps hooked = (Deps) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                new Class<?>[] {Deps.class}, (proxy, method, args) -> {
                    if (method.getName().equals("openSource")) {
                        return hookedOnceAtFirstRead((Source) method.invoke(base, args), hook);
                    }
                    try {
                        return method.invoke(base, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        return run(hooked, out, err, split(rehearsal, "reverse-compare"));
    }

    /** MINOR-1(a): 내용은 같고 체크포인트 버전만 바뀌어도(같은 내용을 다시 저장) 진행 기록이 바뀐 것으로 보고 일치로 답하지 않는다. */
    @Test
    void reverseCompareDoesNotMatchWhenOnlyTheCheckpointVersionChanges() throws Exception {
        String rehearsal = "111";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                int code = reverseCompareWithHookAtFirstRead(pg, rehearsal,
                        () -> store.save(store.load().orElseThrow()), out, err);
                assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("진행 기록이 바뀌었다").doesNotContain("판정: 일치");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * MINOR-1(b): 읽는 동안 잠금을 잡았다 풀고 체크포인트를 다시 저장하면(실행 한 번의 모양) 버전이 올라 감지한다.
     * 한계: 잠금만 잡았다 풀고 체크포인트 버전을 바꾸지 않으면 두 시점 사이에서 보이지 않는다(계약 3.15에 적었다).
     */
    @Test
    void reverseCompareDoesNotMatchWhenALockIsTakenAndReleasedWhileReading() throws Exception {
        String rehearsal = "108";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                int code = reverseCompareWithHookAtFirstRead(pg, rehearsal, () -> {
                    store.acquireRunLock("run-during-compare");
                    store.releaseRunLock("run-during-compare");
                    store.save(store.load().orElseThrow());
                }, out, err);
                assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("진행 기록이 바뀌었다").doesNotContain("판정: 일치");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * NOTE-1: 출처 표식이 사본 행(COPY)인 계정의 갱신 시각만 다르면 사본 행 차이 1건, 일반 값 차이 0건, 일치 아님.
     * 출처 분류를 빼면(명령이 모든 계정을 일반으로 세면) 값 차이가 1건이 되어 이 시험이 실패해야 한다.
     */
    @Test
    void anUpdatedAtChangeOnlyOnACopyOriginAccountIsCountedApartAndIsNotAMatch(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "107";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                java.nio.file.Path keyFile = dir.resolve("updated-at-copies.tsv");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).as(err.toString() + out).isZero();
                List<String> ids = keyIdsOf(keyFile);
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write",
                        "--synthetic-copies", keyFile.toString()))).as("load " + err + out).isZero();
                // 사본 행 계정 하나의 계정 상태 행 갱신 시각만 바꾼다(역변환은 이 행의 updatedAt을 읽는다).
                // 마이크로초 보조 속성을 우선 읽으므로 두 속성을 함께 맞춘다(초 속성 = 마이크로초의 내림). 다른 값은 그대로다.
                client.updateItem(UpdateItemRequest.builder().tableName(names.accountStatus())
                        .key(Map.of("accountId", AttributeValue.builder().s(ids.get(0)).build()))
                        .updateExpression("SET #u = :u, #m = :m")
                        .expressionAttributeNames(Map.of("#u", "updatedAt", "#m", "updatedAtMicros"))
                        .expressionAttributeValues(Map.of(
                                ":u", AttributeValue.builder().n("1700000999").build(),
                                ":m", AttributeValue.builder().n("1700000999123456").build())).build());
                out.reset();
                err.reset();
                int code = run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare"));
                String text = out.toString();
                assertThat(code).as("역변환 비교 " + err + text).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(text).contains("사본 행 계정의 갱신 시각 차이 1건").contains("값 차이 0건").contains("판정: 차이 있음");
                assertThat(text).doesNotContain("판정: 일치").doesNotContain(ids.get(0));
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18 G-5 재현: 적재가 끝난 대상에 원천에 없는 계정이 생기면 재비교는 실패하고 그 계정을 한 건으로 센다. */
    @Test
    void aTargetOnlyAccountAfterLoadMakesRecompareFail() throws Exception {
        String rehearsal = "112";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                addTargetOnlyStatusRow(names, java.util.UUID.randomUUID().toString());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("재비교 미완료").contains("TARGET_ONLY_ACCOUNT=1");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 첫 적재의 쓰기 전에 목록 머리가 저장되고, 저장된 목록은 계정 번호와 요약값만 담는다. */
    @Test
    void theTargetOnlyListIsSavedBeforeTheFirstLoadAndHoldsNoValues() throws Exception {
        String rehearsal = "113";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                var list = store.loadTargetOnlyList().orElseThrow();
                assertThat(list.targetId()).isEqualTo(names.identity() + "|" + names.accountStatus());
                assertThat(list.digests()).isEmpty();
                assertThat(runStoreItem(names, "HEAD").toString()).doesNotContain("@").doesNotContain("password");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 목록 머리가 없으면 대상 전용 계정이 없어도 재비교는 실패한다. */
    @Test
    void aMissingTargetOnlyListMakesRecompareFail() throws Exception {
        String rehearsal = "114";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                client.deleteItem(software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest.builder()
                        .tableName(names.runStore()).key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(),
                                "sk", AttributeValue.builder().s("HEAD").build())).build());
                assertRecompareListMissing(pg, rehearsal);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 건수가 머리와 다른 깨진 목록은 없는 것으로 보고 재비교는 실패한다. */
    @Test
    void aBrokenTargetOnlyListMakesRecompareFail() throws Exception {
        String rehearsal = "115";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                setTonlyHead(names, "count", AttributeValue.builder().n("5").build());
                assertRecompareListMissing(pg, rehearsal);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 다른 대상의 목록은 정상으로 분류하지 않는다. */
    @Test
    void aTargetOnlyListOfAnotherTargetMakesRecompareFail() throws Exception {
        String rehearsal = "116";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                setTonlyHead(names, "targetId", AttributeValue.builder().s("other-identity|other-status").build());
                assertRecompareListMissing(pg, rehearsal);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 저장된 목록은 덮어쓰지 않는다. */
    @Test
    void aSavedTargetOnlyListIsNeverOverwritten() throws Exception {
        String rehearsal = "117";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                String id = "00000000-0000-4000-8000-000000000001";
                org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> store.saveTargetOnlyList(names.identity() + "|" + names.accountStatus(), Map.of(id, "d")))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(store.loadTargetOnlyList().orElseThrow().digests()).isEmpty();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 요약값은 내용이 바뀌면 달라지고, 실행 표식이 붙으면 고정 문자열이다. */
    @Test
    void theTargetOnlyDigestChangesWithContentAndIsRunMarkedWhenMarked() {
        var keyer = new com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer() {
            @Override
            public String indexKey(String normalizedEmail) {
                return "k#" + normalizedEmail;
            }
        };
        MigratedItem active = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.of("accountStatus", "ACTIVE"));
        MigratedItem inactive = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.of("accountStatus", "INACTIVE"));
        MigratedItem marked = new MigratedItem(Table.ACCOUNT_STATUS, "A", null,
                Map.of("accountStatus", "ACTIVE", "xferRunId", "run-1"));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(active)))
                .isEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(active)));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(active)))
                .isNotEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(inactive)));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(marked))).isEqualTo("RUN_MARKED");
    }

    /** 계약 3.18 방어 1(저장 시): 표식이 붙은 대상 전용 계정이 있으면 목록을 쓰지 않고 쓰기 전에 거절한다. 이 검사를 끄면 실패한다. */
    @Test
    void aRunMarkedTargetOnlyAccountIsRefusedBeforeTheListIsWritten() throws Exception {
        String rehearsal = "118";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                client.deleteItem(software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest.builder()
                        .tableName(names.runStore()).key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(),
                                "sk", AttributeValue.builder().s("HEAD").build())).build());
                String id = java.util.UUID.randomUUID().toString();
                client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.accountStatus())
                        .item(Map.of("accountId", AttributeValue.builder().s(id).build(),
                                "accountStatus", AttributeValue.builder().s("ACTIVE").build(),
                                "version", AttributeValue.builder().n("1").build(),
                                "xferRunId", AttributeValue.builder().s("run-118").build()))
                        .build());
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                var deps = pgDeps(pg, client);
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> IdentityTransferOperator.saveTargetOnlyListBeforeLoad(
                                names, client, deps, store, deps.keyer()))
                        .isInstanceOf(IdentityTransferPorts.RefusalBeforeWrite.class)
                        .hasMessageContaining("실행 표식");
                assertThat(runStoreItem(names, "HEAD")).isEmpty();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 앞 시도가 남긴 조각(다른 writeId)이 있어도 머리가 없으면 다음 저장과 재비교가 된다. */
    @Test
    void leftoverTargetOnlyChunksDoNotBlockTheNextSave() throws Exception {
        String rehearsal = "119";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                client.deleteItem(software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest.builder()
                        .tableName(names.runStore()).key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(),
                                "sk", AttributeValue.builder().s("HEAD").build())).build());
                client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.runStore())
                        .item(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(),
                                "sk", AttributeValue.builder().s("LIST#00000000-0000-4000-8000-0000000000aa#000000").build(),
                                "entries", AttributeValue.builder().l(AttributeValue.builder()
                                        .s("00000000-0000-4000-8000-000000000001|digest-old").build()).build()))
                        .build());
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                store.saveTargetOnlyList(names.identity() + "|" + names.accountStatus(), Map.of());
                assertThat(store.loadTargetOnlyList().orElseThrow().digests()).isEmpty();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 요약값 정규형은 구분자·줄바꿈·값 종류가 달라도 서로 같아지지 않는다. */
    @Test
    void theTargetOnlyDigestDoesNotCollideAcrossSeparatorsNewlinesOrValueTypes() {
        var keyer = new com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer() {
            @Override
            public String indexKey(String normalizedEmail) {
                return "k#" + normalizedEmail;
            }
        };
        MigratedItem bar = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("x", "1|y=2"));
        MigratedItem twoAttrs = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("x", "1", "y", "2"));
        MigratedItem newline = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("x", "a\nb"));
        MigratedItem split = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("x", "a"));
        MigratedItem stringOne = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("n", "1"));
        MigratedItem numberOne = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("n", 1));
        MigratedItem stringTrue = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("n", "true"));
        MigratedItem boolTrue = new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("n", true));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(bar)))
                .isNotEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(twoAttrs)));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(newline)))
                .isNotEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(split)));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(stringOne)))
                .isNotEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(numberOne)));
        assertThat(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(stringTrue)))
                .isNotEqualTo(IdentityTransferOperator.targetOnlyDigest(keyer, List.of(boolTrue)));
    }

    /** 계약 3.18: 적재 흐름이 실행 기록 표에 쓴 모든 파티션 키는 허용된 모양(CHECKPOINT, LOCK, INDEX, RUN#...) 안에 있다. 쓰기 뒤 표를 훑어 확인한다(요청을 가로채지는 않는다). */
    @Test
    void everyRunStorePartitionWrittenByTheLoadFlowIsAnAllowedShape() throws Exception {
        String rehearsal = "120";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                var items = client.scan(software.amazon.awssdk.services.dynamodb.model.ScanRequest.builder()
                        .tableName(names.runStore()).build()).items();
                assertThat(items).isNotEmpty();
                for (Map<String, AttributeValue> item : items) {
                    assertThat(item.get("pk").s()).matches("CHECKPOINT|LOCK|INDEX|RUN#.+");
                }
                assertThat(items.stream().anyMatch(item -> item.get("pk").s().equals("RUN#TARGET_ONLY"))).isTrue();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18: 저장 함수 수준에서 실제 저장과 재비교를 잇는다. 대상 전용 계정 하나를 저장하고, 원천이 적재된 상태에서 재비교가 맞아야 한다. */
    @Test
    void aSavedTargetOnlyListWithOneAccountMatchesTheRecheckOnTheLoadedState() throws Exception {
        String rehearsal = "121";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                client.deleteItem(software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest.builder()
                        .tableName(names.runStore()).key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(),
                                "sk", AttributeValue.builder().s("HEAD").build())).build());
                addTargetOnlyStatusRow(names, java.util.UUID.randomUUID().toString());
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                var deps = pgDeps(pg, client);
                IdentityTransferOperator.saveTargetOnlyListBeforeLoad(names, client, deps, store, deps.keyer());
                assertThat(store.loadTargetOnlyList().orElseThrow().digests()).hasSize(1);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 계약 3.18(기존 규칙 확인): 원천 계정이 사본 목록에서 빠지면 그 계정의 대상 행은 목록 밖의 잔여 항목이다.
     * 준비용 0건 검사(STAGING_NOT_EMPTY)가 막고, 적재는 쓰기 전에 거절된다. 규칙은 바꾸지 않는다.
     */
    @Test
    void aSourceAccountLeftOutOfTheCopyListIsLeftoverAndRefusedBeforeAnyWrite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "123";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                createSourceWithRehearsalCommand(pg, rehearsal);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path keyFile = dir.resolve("copies.tsv");
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).as(err.toString() + out).isZero();
                List<String> lines = java.nio.file.Files.readAllLines(keyFile);
                java.nio.file.Files.write(keyFile, lines.subList(1, lines.size()));
                long before = countStagingItems(names);

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check", "--synthetic-copies", keyFile.toString())))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString() + err).contains("STAGING_NOT_EMPTY");

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write",
                        "--synthetic-copies", keyFile.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(countStagingItems(names)).isEqualTo(before);
                assertThat(runStoreItem(names, "HEAD")).isEmpty();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 계약 3.18 MAJOR-1 재현: 사본 목록에 원천에 없는 계정이 있으면 점검·적재가 쓰기 전에 거절하고 두 표는 그대로다.
     * 원천에서 계정을 지운 것과 같은 상태(원천에 없는 계정의 상태 행만 대상에 남음)를 만든다.
     */
    @Test
    void aCopyListNamingAnAccountOutsideTheSourceIsRefusedBeforeAnyWrite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "122";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                createSourceWithRehearsalCommand(pg, rehearsal);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path keyFile = dir.resolve("copies.tsv");
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).as(err.toString() + out).isZero();
                String foreign = "00000000-0000-4000-8000-0000000000bb";
                addTargetOnlyStatusRow(names, foreign);
                java.nio.file.Files.writeString(keyFile, java.nio.file.Files.readString(keyFile)
                        + "ACCOUNT_STATUS\t" + foreign + "\t-\n");
                long before = countStagingItems(names);

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check", "--synthetic-copies", keyFile.toString())))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString() + err).contains("COPY_NOT_IN_SOURCE");

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write",
                        "--synthetic-copies", keyFile.toString()))).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(out.toString() + err).contains("COPY_NOT_IN_SOURCE");
                assertThat(countStagingItems(names)).isEqualTo(before);
                assertThat(runStoreItem(names, "HEAD")).isEmpty();
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 계약 3.18 MAJOR-1 (a) 단위 시험: 준비용 첫 적재는 대상 전용 계정이 하나라도 있으면 쓰기 전에 거절한다. 이 검사를 빼면 실패한다. */
    @Test
    void aStagingFirstLoadWithATargetOnlyAccountIsRefusedBeforeTheListIsWritten() {
        IdentityTransferOperator.refuseStagingTargetOnly(Map.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> IdentityTransferOperator.refuseStagingTargetOnly(Map.of("id", "digest")))
                .isInstanceOfSatisfying(IdentityTransferPorts.RefusalBeforeWrite.class,
                        refused -> assertThat(refused.code()).isEqualTo("TARGET_ONLY_IN_STAGING"));
    }

    /** 계약 3.18 MINOR-1: 실행 표식 속성 세 개 각각만 있어도 표식 계정이다(속성마다 시험). */
    @Test
    void aTargetOnlyAccountWithOnlyTheRunIdMarkerIsRunMarked() {
        assertThat(IdentityTransferOperator.targetOnlyDigest(markKeyer(), List.of(
                new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("xferRunId", "run-1")))))
                .isEqualTo("RUN_MARKED");
    }

    @Test
    void aTargetOnlyAccountWithOnlyTheWrittenVersionMarkerIsRunMarked() {
        assertThat(IdentityTransferOperator.targetOnlyDigest(markKeyer(), List.of(
                new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("xferWrittenVersion", 3)))))
                .isEqualTo("RUN_MARKED");
    }

    @Test
    void aTargetOnlyAccountWithOnlyTheStatusOriginMarkerIsRunMarked() {
        assertThat(IdentityTransferOperator.targetOnlyDigest(markKeyer(), List.of(
                new MigratedItem(Table.ACCOUNT_STATUS, "A", null, Map.<String, Object>of("xferStatusOrigin", "COPY")))))
                .isEqualTo("RUN_MARKED");
    }

    private static com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer markKeyer() {
        return new com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer() {
            @Override
            public String indexKey(String normalizedEmail) {
                return "k#" + normalizedEmail;
            }
        };
    }

    /** 계약 3.17(다): 기본 간격은 125ms(2 WCU ÷ 16 WCU/s)다. */
    @Test
    void theDefaultStatusWriteIntervalIs125Milliseconds() {
        assertThat(StatusWritePacer.INTERVAL_NANOS).isEqualTo(125_000_000L);
    }

    /**
     * 계약 3.17(다): 쓰기 실행(load)은 상태 테이블 쓰기 슬롯을 간격 단위로 예약한다. 예약기를 끈 연결로 바꾸면 이 시험이 실패한다.
     * 시계와 대기를 가짜로 바꿔 대기 시간이 모두 간격의 배수인지 본다.
     */
    @Test
    void loadReservesStatusWriteSlotsAtTheInterval() throws Exception {
        String rehearsal = "125";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        long[] now = {0L};
        List<Long> pauses = new ArrayList<>();
        StatusWritePacer pacer = new StatusWritePacer(() -> now[0], nanos -> {
            pauses.add(nanos);
            now[0] += nanos;
        }, StatusWritePacer.INTERVAL_NANOS);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(TransferTestFixtures.sample()), client).withPacer(pacer),
                out, err, split(rehearsal, "load", "--confirm-write"))).as(err.toString() + out).isZero();
        assertThat(pauses).isNotEmpty();
        assertThat(pauses).allMatch(p -> p > 0 && p % StatusWritePacer.INTERVAL_NANOS == 0);
    }

    /** 계약 3.17(다): 되돌리기도 상태 테이블 쓰기 슬롯을 간격 단위로 예약한다. 예약기를 끈 연결로 바꾸면 이 시험이 실패한다. */
    @Test
    void rollbackReservesStatusWriteSlotsAtTheInterval() throws Exception {
        String rehearsal = "126";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).as(err.toString() + out).isZero();
        List<String> ids = runIdsFrom(out.toString());
        long[] now = {0L};
        List<Long> pauses = new ArrayList<>();
        StatusWritePacer pacer = new StatusWritePacer(() -> now[0], nanos -> {
            pauses.add(nanos);
            now[0] += nanos;
        }, StatusWritePacer.INTERVAL_NANOS);
        out.reset();
        err.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client).withPacer(pacer), out, err,
                split(rehearsal, "rollback", "--run-ids", ids.get(0), "--confirm-rollback"))).as(err.toString() + out).isZero();
        assertThat(pauses).isNotEmpty();
        assertThat(pauses).allMatch(p -> p > 0 && p % StatusWritePacer.INTERVAL_NANOS == 0);
    }

    /** 계약 3.17(바): 되돌린 뒤 같은 연습 번호로 다시 적재하면 재비교가 일치한다(사본 목록 없는 왕복). */
    @Test
    void rollbackThenLoadAgainAndRecompareMatches() throws Exception {
        String rehearsal = "124";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        Snapshot source = TransferTestFixtures.sample();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).as(err.toString() + out).isZero();
        List<String> ids = runIdsFrom(out.toString());
        assertThat(ids).hasSize(1);
        out.reset();
        err.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "rollback", "--run-ids", ids.get(0), "--confirm-rollback"))).as(err.toString() + out).isZero();
        out.reset();
        err.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "load", "--confirm-write"))).as(err.toString() + out).isZero();
        out.reset();
        err.reset();
        assertThat(run(new TestDeps(new TransferTestFixtures.MemorySource(source), client), out, err,
                split(rehearsal, "recompare"))).as(err.toString() + out).isEqualTo(IdentityTransferOperator.EXIT_COMPLETE);
    }

    private static void addTargetOnlyStatusRow(IdentityTransferOperator.Names names, String id) {
        client.putItem(software.amazon.awssdk.services.dynamodb.model.PutItemRequest.builder().tableName(names.accountStatus())
                .item(Map.of("accountId", AttributeValue.builder().s(id).build(),
                        "accountStatus", AttributeValue.builder().s("ACTIVE").build(),
                        "version", AttributeValue.builder().n("1").build()))
                .build());
    }

    private static Map<String, AttributeValue> runStoreItem(IdentityTransferOperator.Names names, String sk) {
        return client.getItem(software.amazon.awssdk.services.dynamodb.model.GetItemRequest.builder()
                .tableName(names.runStore()).consistentRead(true)
                .key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(), "sk", AttributeValue.builder().s(sk).build()))
                .build()).item();
    }

    private static void setTonlyHead(IdentityTransferOperator.Names names, String attr, AttributeValue value) {
        client.updateItem(software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest.builder()
                .tableName(names.runStore())
                .key(Map.of("pk", AttributeValue.builder().s("RUN#TARGET_ONLY").build(), "sk", AttributeValue.builder().s("HEAD").build()))
                .updateExpression("SET #a = :v").expressionAttributeNames(Map.of("#a", attr))
                .expressionAttributeValues(Map.of(":v", value)).build());
    }

    private static void assertRecompareListMissing(PostgresSourceFixture pg, String rehearsal) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare")))
                .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
        assertThat(out.toString()).contains("재비교 미완료").contains("TARGET_ONLY_LIST_MISSING=1");
    }

    /** 잠금이 잡혀 있으면(진행 중이거나 끊긴 실행) 일치로 답하지 않는다. */
    @Test
    void reverseCompareDoesNotMatchWhileALockIsHeld() throws Exception {
        String rehearsal = "98";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                store.acquireRunLock("run-held-by-test");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("잠금이 잡혀 있다").doesNotContain("판정: 일치");
                store.releaseRunLock("run-held-by-test");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** MINOR-4: Aurora 표시가 있으면 역변환 비교는 읽기 전에 종료 2로 거절하고 건수를 내지 않는다. */
    @Test
    void reverseCompareRefusesAnAuroraSourceBeforeReadingAnything() throws Exception {
        String rehearsal = "99";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                try (java.sql.Connection c = pg.admin(RehearsalSourceGuard.SOURCE_DB); java.sql.Statement s = c.createStatement()) {
                    s.execute("CREATE FUNCTION public.aurora_version() RETURNS integer LANGUAGE sql AS 'SELECT 1'");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString() + out).contains("Aurora 표시").doesNotContain("원천 계정").doesNotContain("판정:");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * MINOR-5: 계획의 최소 권한(회원 표 3개, 이력 표, USAGE)만 가진 역할은 구조 확인에서 거절된다.
     * 어떤 종료 코드와 사유인지 그대로 단언한다.
     */
    @Test
    void theMinimalPlannedRoleIsRefusedByTheStructureCheckWithAStableReason() throws Exception {
        String rehearsal = "100";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                createReaderRole(pg);
                grantReader(pg, List.of("platform_accounts", "password_credentials", "external_identities", "flyway_schema_history"));
                Deps reader = pgDeps(pg, client, READER_ROLE, READER_PASSWORD.toCharArray());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                int code = run(reader, out, err, split(rehearsal, "check"));
                // 구조 확인이 PARTIAL로 열기 단계에서 멈춘다. 읽기 전, 쓰기 전이므로 종료 2(쓰기 전 거절)다.
                assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("SOURCE_STRUCTURE_MISMATCH").contains("쓰기 전, 아무것도 쓰지 않음");
                assertThat(err.toString()).doesNotContain("PARTIAL");
                assertThat(err.toString() + out).doesNotContain(READER_PASSWORD);
                out.reset();
                err.reset();
                int loadCode = run(reader, out, err, split(rehearsal, "load", "--confirm-write"));
                assertThat(loadCode).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("SOURCE_STRUCTURE_MISMATCH");
                assertThat(stagingCount(stagingNames(rehearsal))).isZero();
            } finally {
                dropSourceDatabase(pg);
                dropReaderRole(pg);
            }
        }
    }

    private static long stagingCount(IdentityTransferOperator.Names names) {
        return client.scan(ScanRequest.builder().tableName(names.identity()).build()).count()
                + client.scan(ScanRequest.builder().tableName(names.accountStatus()).build()).count();
    }

    /** 읽기 전용 역할(전체 권한)로 사본 행 넣기, 적재, 역변환 비교가 모두 통과한다. */
    @Test
    void readOnlyRoleRunsCopiesLoadAndReverseCompare(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String rehearsal = "101";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                createReaderRole(pg);
                List<String> all = new java.util.ArrayList<>(IdentityDatabaseSchema.TABLES);
                all.add("flyway_schema_history");
                grantReader(pg, all);
                Deps reader = pgDeps(pg, client, READER_ROLE, READER_PASSWORD.toCharArray());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                java.nio.file.Path keyFile = dir.resolve("reader-copies.tsv");
                assertThat(run(reader, out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal", "--out",
                        keyFile.toString()))).as(err.toString() + out).isZero();
                out.reset();
                assertThat(run(reader, out, err, split(rehearsal, "load", "--confirm-write", "--synthetic-copies",
                        keyFile.toString()))).as(err.toString() + out).isZero();
                out.reset();
                assertThat(run(reader, out, err, split(rehearsal, "reverse-compare"))).as(err.toString() + out).isZero();
                assertThat(out.toString()).contains("판정: 일치");
                assertThat(stagingStatusCount(names)).isEqualTo(RehearsalSourcePrep.ACCOUNTS);
            } finally {
                dropSourceDatabase(pg);
                dropReaderRole(pg);
            }
        }
    }

    /** 사본 행 목록(ACCOUNT_STATUS, 계정 번호, "-")을 파일로 읽는다. */
    private static List<String> keyIdsOf(java.nio.file.Path file) throws java.io.IOException {
        List<String> ids = new java.util.ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(file)) {
            ids.add(line.split("\t")[1]);
        }
        return ids;
    }

    private static Map<String, AttributeValue> rowOf(IdentityTransferOperator.Names names, String id) {
        return client.getItem(software.amazon.awssdk.services.dynamodb.model.GetItemRequest.builder()
                .tableName(names.accountStatus()).key(Map.of("accountId", AttributeValue.builder().s(id).build()))
                .consistentRead(true).build()).item();
    }

    private static void setRevocation(IdentityTransferOperator.Names names, String id, String attr) {
        client.updateItem(software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest.builder()
                .tableName(names.accountStatus()).key(Map.of("accountId", AttributeValue.builder().s(id).build()))
                .updateExpression("SET #a = :n").expressionAttributeNames(Map.of("#a", attr))
                .expressionAttributeValues(Map.of(":n", AttributeValue.builder().n("1700000000").build())).build());
    }

    /**
     * 회수 시각이 있는 사본 행(revokedAfter, mcpRevokedAfter, 둘 다)과 없는 행을 섞어 목록과 함께 적재하고,
     * 적재·재비교·역변환 비교·되돌리기 뒤에도 값이 그대로인지 본다.
     */
    @Test
    void copyRowsWithRevocationTimesSurviveListedLoadCompareAndRollback(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "103";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                java.nio.file.Path keyFile = dir.resolve("revocation-copies.tsv");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).as(err.toString() + out).isZero();
                List<String> ids = keyIdsOf(keyFile);
                assertThat(ids).hasSize(RehearsalSourcePrep.COPY_ACCOUNTS);
                // 0: revokedAfter만, 1: mcpRevokedAfter만, 2: 둘 다, 3~: 없음
                setRevocation(names, ids.get(0), "revokedAfter");
                setRevocation(names, ids.get(1), "mcpRevokedAfter");
                setRevocation(names, ids.get(2), "revokedAfter");
                setRevocation(names, ids.get(2), "mcpRevokedAfter");
                Map<String, Map<String, AttributeValue>> planted = new java.util.HashMap<>();
                for (String id : ids) {
                    planted.put(id, rowOf(names, id));
                }
                assertThat(planted.get(ids.get(0))).containsKey("revokedAfter");
                assertThat(planted.get(ids.get(1))).containsKey("mcpRevokedAfter");
                assertThat(planted.get(ids.get(2))).containsKeys("revokedAfter", "mcpRevokedAfter");
                assertThat(planted.get(ids.get(3))).doesNotContainKeys("revokedAfter", "mcpRevokedAfter");

                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write",
                        "--synthetic-copies", keyFile.toString()))).as("load " + err + out).isZero();
                String loadedOut = out.toString();
                for (String id : ids) {
                    Map<String, AttributeValue> now = rowOf(names, id);
                    assertThat(now).as("행 전체 속성 보존 " + id).isEqualTo(planted.get(id));
                    for (String attr : List.of("version", "accountStatus", "devAiAccess", "revokedAfter", "mcpRevokedAfter")) {
                        assertThat(now.get(attr)).as("값 보존 " + attr).isEqualTo(planted.get(id).get(attr));
                    }
                }
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare"))).as("recompare " + err + out).isZero();
                assertThat(out.toString()).contains("재비교 완료(일치)");
                out.reset();
                int cmp = run(pgDeps(pg, client), out, err, split(rehearsal, "reverse-compare"));
                assertThat(out.toString()).as("역변환 비교 " + err + out).contains("판정:");
                assertThat(cmp).as("역변환 비교 종료 " + out).isZero();
                List<String> all = runIdsFrom(loadedOut);
                assertThat(all).isNotEmpty();
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rollback", "--run-ids",
                        String.join(",", all), "--confirm-rollback"))).as("rollback " + err + out).isZero();
                assertThat(stagingCount(names)).as("되돌린 뒤 identity 0건, 사본 행만 남는다").isEqualTo(RehearsalSourcePrep.COPY_ACCOUNTS);
                for (String id : ids) {
                    Map<String, AttributeValue> now = rowOf(names, id);
                    assertThat(now).as("행 전체 속성 보존 " + id).isEqualTo(planted.get(id));
                    for (String attr : List.of("version", "accountStatus", "devAiAccess", "revokedAfter", "mcpRevokedAfter")) {
                        assertThat(now.get(attr)).as("되돌린 뒤 값 보존 " + attr).isEqualTo(planted.get(id).get(attr));
                    }
                }
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 사본 행이 있는 상태에서 목록 없이 적재하면 STAGING_NOT_EMPTY로 쓰기 전에 거절한다.
     * 회수 시각이 있는 행과 없는 행 모두 같다.
     */
    @Test
    void loadWithoutAListRefusesWithStagingNotEmptyForCopyRowsWithAndWithoutRevocation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "104";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                java.nio.file.Path keyFile = dir.resolve("unlisted.tsv");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).isZero();
                List<String> ids = keyIdsOf(keyFile);
                // 회수 시각이 없는 사본 행만 있을 때
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write")))
                        .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("PRELOAD_CHECK_FAILED");
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check"))).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("STAGING_NOT_EMPTY");
                assertThat(stagingCount(names)).isEqualTo(RehearsalSourcePrep.COPY_ACCOUNTS);
                // 회수 시각이 있는 사본 행을 섞은 뒤에도 같은 거절이다
                setRevocation(names, ids.get(0), "revokedAfter");
                setRevocation(names, ids.get(1), "mcpRevokedAfter");
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "load", "--confirm-write")))
                        .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
                assertThat(err.toString()).contains("PRELOAD_CHECK_FAILED");
                out.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "check"))).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("STAGING_NOT_EMPTY");
                assertThat(stagingCount(names)).as("거절 뒤에도 쓰기 0건").isEqualTo(RehearsalSourcePrep.COPY_ACCOUNTS);
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /**
     * 실제 연습 모양: 사본 행 30개와 목록을 주고 두 번째 쓰기에서 끊은 뒤 재비교의 발견 목록을 단언한다.
     * 문서 기준(harness-foundation-docs cde59620의 준비·백업 계획, '재비교 판정 기준' 절): DIFFERS.ACCOUNT_STATUS는 0이 정상,
     * DIFFERS.IDENTITY·TARGET_ONLY·REJECTED·VERIFY 계열은 비정상. 이 시험은 정확한 건수 전체를 단언한다.
     */
    @Test
    void recompareAfterAListedLoadIsKilledReportsTheDocumentedCodeCounts(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String rehearsal = "105";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            createSourceWithRehearsalCommand(pg, rehearsal);
            try {
                java.nio.file.Path keyFile = dir.resolve("kill-copies.tsv");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "rehearsal-copies", "--confirm-rehearsal",
                        "--out", keyFile.toString()))).isZero();

                // 아무것도 쓰지 않은 상태: 전부 빠져 있다
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, client), out, err, split(rehearsal, "recompare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                String empty = out.toString();
                assertThat(empty).contains("재비교 미완료").contains("MISSING.IDENTITY/ACCT#/PROFILE=300");

                // 목록과 함께 적재하되 두 번째 쓰기에서 끊는다
                out.reset();
                err.reset();
                assertThat(run(pgDeps(pg, failingWriteClient(2)), out, err, split(rehearsal, "load", "--confirm-write",
                        "--synthetic-copies", keyFile.toString()))).as("끊긴 적재 " + err + out)
                        .isEqualTo(IdentityTransferOperator.EXIT_ERROR);
                out.reset();
                err.reset();
                int code = run(pgDeps(pg, client), out, err, split(rehearsal, "recompare"));
                String mid = out.toString();
                assertThat(code).as("재비교 출력 " + mid).isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(mid).contains("재비교 미완료");
                // 정확한 건수 전체: 대상 상태 행 270개, 나머지 네 발견 각 299개, 그 밖의 발견 없음.
                Map<String, Integer> found = new TreeMap<>();
                java.util.regex.Matcher codes = Pattern.compile(
                        "([A-Z_]+(?:\\.[^=\\s,\\[\\]]+)?)=(\\d+)").matcher(mid);
                while (codes.find()) {
                    found.merge(codes.group(1), Integer.parseInt(codes.group(2)), Integer::sum);
                }
                assertThat(found).as("발견 건수 전체: " + mid).isEqualTo(new TreeMap<>(Map.of(
                        "MISSING.ACCOUNT_STATUS/ID/-", 270,
                        "MISSING.IDENTITY/ACCT#/CRED#", 299,
                        "MISSING.IDENTITY/ACCT#/PROFILE", 299,
                        "MISSING.IDENTITY/EMAIL#/OWNER", 299,
                        "MISSING.IDENTITY/LOGIN#/OWNER", 299)));
                assertThat(codeCount(mid, "DIFFERS.ACCOUNT_STATUS")).as("DIFFERS.ACCOUNT_STATUS는 0이 정상: " + mid).isZero();
                for (String bad : List.of("DIFFERS.IDENTITY", "TARGET_ONLY", "REJECTED", "VERIFY")) {
                    assertThat(mid).as("비정상 발견 " + bad + ": " + mid).doesNotContain(bad);
                }
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }

    /** 발견 목록에서 한 코드의 건수. 없으면 0이다. 발견 목록 형식은 "KEY=건수, KEY=건수".*/
    private static int codeCount(String text, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(key) + "=(\\d+)").matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /**
     * MINOR-1 시험: 재비교 도중(원천 읽기가 끝난 뒤) 체크포인트가 바뀌면 일치로 답하지 않는다.
     * 원천은 두 번째로 열릴 때(재비교가 여는 쪽)의 첫 읽기 전에 체크포인트를 바꾼다.
     */
    @Test
    void reverseCompareDoesNotMatchWhenTheRunRecordChangesDuringTheForwardRecheck() throws Exception {
        String rehearsal = "106";
        createStagingIdentityTables(rehearsal);
        createRunTable(rehearsal);
        IdentityTransferOperator.Names names = stagingNames(rehearsal);
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            try {
                loadedStaging(pg, rehearsal, client);
                DynamoRunStore store = new DynamoRunStore(client, names.runStore(), names.identity(), names.accountStatus());
                IdentityTransferPorts.Checkpoint saved = store.load().orElseThrow();
                Deps base = pgDeps(pg, client);
                java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
                Deps hooked = (Deps) Proxy.newProxyInstance(IdentityTransferOperatorDynamoLocalTest.class.getClassLoader(),
                        new Class<?>[] {Deps.class}, (proxy, method, args) -> {
                            if (method.getName().equals("openSource")) {
                                Source opened = (Source) method.invoke(base, args);
                                // 1번째 열기는 역변환용 원천 읽기, 2번째 열기는 정방향 재비교용이다
                                if (opens.incrementAndGet() == 2) {
                                    return hookedOnceAtFirstRead(opened,
                                            () -> bumpCheckpointProcessed(store, saved, saved.targetId()));
                                }
                                return opened;
                            }
                            try {
                                return method.invoke(base, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                assertThat(run(hooked, out, err, split(rehearsal, "reverse-compare")))
                        .isEqualTo(IdentityTransferOperator.EXIT_INCOMPLETE);
                assertThat(out.toString()).contains("진행 기록이 바뀌었다").doesNotContain("판정: 일치");
            } finally {
                dropSourceDatabase(pg);
            }
        }
    }
}
