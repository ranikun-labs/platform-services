package com.ranikunlabs.platform.identity.migration;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.migration.IdentityFullRecheck.RecheckReport;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Outcome;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemoryCheckpoint;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemorySource;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemoryTarget;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 이관 실행 틀을 실제 DynamoDB 엔진(DynamoDB Local 인메모리, 내장 서버)에 대고 시험한다(RPL-601). Docker는 필요 없다.
 * 쓰기, 재실행 중복 없음, 중단 뒤 이어 하기, 되돌리기, 전체 재비교(누락·값 차이)를 본다.
 * 대상 구현은 운영 클래스 {@link DynamoIdentityTransferTarget}을 쓰고, 시험 훅만 {@link DynamoTransferTestTarget}으로 끼운다. 실제 AWS에는 연결하지 않는다.
 */
class IdentityTransferDynamoLocalTest {

    private static final String VERSION = "identity-transfer-runner/1";
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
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

    /** 테스트마다 새 테이블 두 개. identity는 pk·sk, account-status는 accountId 키다. */
    private static DynamoTransferTestTarget freshTarget() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String identity = "identity-it-" + suffix;
        String status = "account-status-it-" + suffix;
        client.createTable(CreateTableRequest.builder().tableName(identity)
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        client.createTable(CreateTableRequest.builder().tableName(status)
                .attributeDefinitions(attr("accountId"))
                .keySchema(key("accountId", KeyType.HASH))
                .billingMode(BillingMode.PAY_PER_REQUEST).build());
        return new DynamoTransferTestTarget(client, identity, status);
    }

    private static AttributeDefinition attr(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static IdentityTransferRunner runner(MemorySource source, DynamoTransferTestTarget target,
                                                 MemoryCheckpoint checkpoint) {
        return new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER, source, target, checkpoint);
    }

    /** 메모리 기준 결과(깨끗한 한 번 실행). 엔진 내용과 같아야 한다. */
    private static Map<String, MigratedItem> expectedStore(Snapshot source) {
        MemoryTarget clean = new MemoryTarget();
        new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER, new MemorySource(source), clean,
                new MemoryCheckpoint()).run(Options.write(VERSION));
        return IdentityTransferRunnerTest.withoutRunMarkers(clean.store);
    }

    @Test
    void writeThenRerunOnRealEngineWritesOnceWithoutDuplicates() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();

        RunResult first = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(first.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(first.report().complete()).isTrue();
        assertThat(IdentityTransferRunnerTest.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
        Map<String, MigratedItem> afterFirst = target.snapshot();

        RunResult rerun = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(rerun.report().count(Outcome.WRITTEN)).isZero();
        assertThat(rerun.report().count(Outcome.ALREADY_LOADED)).isEqualTo(3);
        assertThat(rerun.report().complete()).isTrue();
        assertThat(target.snapshot()).isEqualTo(afterFirst);
        assertThat(target.snapshot()).hasSize(17);
    }

    @Test
    void interruptedRunResumesOnRealEngineToTheSameStateAsCleanRun() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;

        assertThatThrownBy(() -> runner(new MemorySource(source), target, checkpoint).run(Options.write(VERSION)))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.processed()).isEqualTo(1L);

        target.failWriteAt = -1;
        RunResult resumed = runner(new MemorySource(source), target, checkpoint).run(Options.write(VERSION));
        assertThat(resumed.report().resumed()).isTrue();
        assertThat(resumed.report().readFromStart()).isFalse();
        assertThat(resumed.report().complete()).isTrue();
        assertThat(IdentityTransferRunnerTest.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
    }

    @Test
    void rollbackRemovesAccountGroupsOnRealEngineAndRewriteRestoresThem() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION));

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);
        assertThat(applied.accountsTargeted()).isEqualTo(3);
        assertThat(applied.itemsTargeted()).isEqualTo(17);
        assertThat(target.snapshot()).isEmpty();

        RunResult again = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(again.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(IdentityTransferRunnerTest.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
    }

    @Test
    void recheckOnRealEngineFindsOneMissingAndOneValueDifferenceAndWritesNothing() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(recheck(source, target).complete()).isTrue();

        // 값 차이 1건: 개수는 그대로 두고 BOB 상태의 version만 바꾼다.
        client.putItem(PutItemRequest.builder().tableName(statusTableName(target)).item(Map.of(
                "accountId", s(IdentityTransferRunnerTest.BOB.toString()),
                "accountStatus", s("INACTIVE"),
                "version", n(9L),
                "updatedAt", n(1_700_000_200L),
                "updatedAtMicros", n(1_700_000_200_000_000L),
                "devAiAccess", s("GRANTED"))).build());
        // 누락 1건: ANN의 PROFILE 항목을 지운다.
        client.deleteItem(DeleteItemRequest.builder().tableName(identityTableName(target))
                .key(Map.of("pk", s("ACCT#" + IdentityTransferRunnerTest.ANN), "sk", s("PROFILE"))).build());

        Map<String, MigratedItem> before = target.snapshot();
        RecheckReport report = recheck(source, target);
        assertThat(target.snapshot()).isEqualTo(before);
        assertThat(report.complete()).isFalse();
        assertThat(report.findings())
                .containsEntry("MISSING.IDENTITY/ACCT#/PROFILE", 1L)
                .containsKey("DIFFERS.ACCOUNT_STATUS/ID/-");
        assertThat(report.findings().get("DIFFERS.ACCOUNT_STATUS/ID/-")).isEqualTo(1L);
        assertThat(report.toString()).doesNotContain("@example.test").doesNotContain("SYNTHETIC");
    }

    @Test
    void rollbackSkipsAccountChangedBetweenCheckAndDeleteOnRealEngine() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION));
        // 조회와 검사가 끝난 뒤, 조건부 삭제 직전에 ANN 상태 값이 바뀐다. 조건식이 이를 막아야 한다.
        target.beforeDeleteTransact = () -> {
            client.putItem(PutItemRequest.builder().tableName(statusTableName(target)).item(Map.of(
                    "accountId", s(IdentityTransferRunnerTest.ANN.toString()),
                    "accountStatus", s("SUSPENDED"),
                    "version", n(7L),
                    "updatedAt", n(1_700_000_100L),
                    "updatedAtMicros", n(1_700_000_100_000_000L),
                    "devAiAccess", s("GRANTED"))).build());
            target.beforeDeleteTransact = () -> { };
        };

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        Map<String, MigratedItem> after = target.snapshot();
        assertThat(after).containsKey("ACCOUNT_STATUS|" + IdentityTransferRunnerTest.ANN + "|null");
        assertThat(after.get("ACCOUNT_STATUS|" + IdentityTransferRunnerTest.ANN + "|null").attribute("version")).isEqualTo(7L);
    }

    @Test
    void rollbackRefusesWhenRevocationAttributeAppearsBetweenCheckAndDeleteOnRealEngine() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION));
        // 조회 뒤 삭제 직전에 ANN 상태에 회수 속성이 붙는다(런타임 회수 경로). 조건식이 삭제를 막아야 한다.
        target.beforeDeleteTransact = () -> {
            client.updateItem(UpdateItemRequest.builder().tableName(statusTableName(target))
                    .key(Map.of("accountId", s(IdentityTransferRunnerTest.ANN.toString())))
                    .updateExpression("SET revokedAfter = :v")
                    .expressionAttributeValues(Map.of(":v", n(1_700_000_400L))).build());
            target.beforeDeleteTransact = () -> { };
        };

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(target.snapshot()).containsKey("ACCOUNT_STATUS|" + IdentityTransferRunnerTest.ANN + "|null");
    }

    private static Snapshot withExternals(int count) {
        Snapshot base = IdentityTransferRunnerTest.sample();
        List<ExternalRow> externals = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            externals.add(new ExternalRow(IdentityTransferRunnerTest.ANN, "google", "synthetic-sub-" + i, 1_700_000_300_500_000L));
        }
        return new Snapshot(base.accounts(), base.credentials(), externals);
    }

    @Test
    void recoveryAfterProcessDeathRestoresTheRunsAccountsOnRealEngineWithPagedScans() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        RunResult written = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        String runId = String.valueOf(written.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                .findFirst().orElseThrow().attribute("xferRunId"));
        target.setScanLimit(1); // 목록 조회를 여러 페이지로 나눈다.

        IdentityTransferRunner.RecoveryReport applied = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 1, true);

        assertThat(applied.accountsWithMarker()).isEqualTo(3);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(applied.rollback().itemsTargeted()).isEqualTo(17);
        assertThat(target.snapshot()).isEmpty();
    }

    @Test
    void recoveryKeepsAccountChangedByRuntimeUpdateOnRealEngine() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget target = freshTarget();
        RunResult written = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION));
        String runId = String.valueOf(written.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                .findFirst().orElseThrow().attribute("xferRunId"));
        // 런타임 갱신을 흉내 낸다: 속성 단위 UpdateItem으로 version을 올린다(표식은 남는다).
        client.updateItem(UpdateItemRequest.builder().tableName(statusTableName(target))
                .key(Map.of("accountId", s(IdentityTransferRunnerTest.BOB.toString())))
                .updateExpression("SET #v = :v").expressionAttributeNames(Map.of("#v", "version"))
                .expressionAttributeValues(Map.of(":v", n(9L))).build());

        IdentityTransferRunner.RecoveryReport applied = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);

        assertThat(applied.rollback().accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(target.snapshot()).containsKey("ACCOUNT_STATUS|" + IdentityTransferRunnerTest.BOB + "|null");
    }

    @Test
    void groupOfNinetyNineItemsIsWrittenAndNinetyNinePlusTwoIsIsolatedBeforeAnyWrite() {
        // 계정 묶음 = 상태 1 + 식별 4 + 외부 계정당 2. 외부 47개면 99항목, 48개면 101항목이다.
        DynamoTransferTestTarget ok = freshTarget();
        RunResult fits = runner(new MemorySource(withExternals(47)), ok, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(fits.report().results().stream().filter(r -> r.accountId().equals(IdentityTransferRunnerTest.ANN))
                .findFirst().orElseThrow().outcome()).isEqualTo(Outcome.WRITTEN);
        assertThat(fits.createdItems().stream().filter(i -> IdentityTransferRunner.accountOf(i)
                .equals(IdentityTransferRunnerTest.ANN.toString())).count()).isEqualTo(99L);

        DynamoTransferTestTarget over = freshTarget();
        RunResult tooBig = runner(new MemorySource(withExternals(48)), over, new MemoryCheckpoint()).run(Options.write(VERSION));
        assertThat(tooBig.report().results().stream().filter(r -> r.accountId().equals(IdentityTransferRunnerTest.ANN))
                .findFirst().orElseThrow().reasons()).containsExactly("GROUP_TOO_LARGE");
        assertThat(over.snapshot().values().stream().noneMatch(i -> i.pk().contains(IdentityTransferRunnerTest.ANN.toString())
                || IdentityTransferRunnerTest.ANN.toString().equals(i.pk()))).isTrue();
    }

    private static RecheckReport recheck(Snapshot source, DynamoTransferTestTarget target) {
        return new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER, new MemorySource(source), target).run(100);
    }

    private static String identityTableName(DynamoTransferTestTarget target) {
        return target.identityTableName();
    }

    private static String statusTableName(DynamoTransferTestTarget target) {
        return target.statusTableName();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    // ---- RPL-601 강화: 읽기 방식, 취소 원인 구분, 멱등 토큰, 응답 유실 뒤 재실행 ----

    /** 쓰기 요청을 가로채는 훅. {@code real}로 실제 호출을 넘길 수 있다. */
    interface TransactHook {
        TransactWriteItemsResponse apply(TransactWriteItemsRequest request, DynamoDbClient real);
    }

    /** 호출 횟수를 세고 쓰기 요청만 훅으로 넘기는 클라이언트 감싸기. */
    private static DynamoDbClient instrument(Map<String, Integer> calls, TransactHook hook) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    calls.merge(name, 1, Integer::sum);
                    if ("transactWriteItems".equals(name) && hook != null) {
                        return hook.apply((TransactWriteItemsRequest) args[0], client);
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static boolean hasDelete(TransactWriteItemsRequest request) {
        return request.transactItems().stream().anyMatch(a -> a.delete() != null);
    }

    @Test
    void readsScanEachTableOnceForTheWholeRollbackNotOncePerAccount() {
        Snapshot source = IdentityTransferRunnerTest.sample(); // 계정 3개
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION));
        Map<String, Integer> calls = new HashMap<>();
        DynamoIdentityTransferTarget counted = new DynamoIdentityTransferTarget(
                instrument(calls, null), base.identityTableName(), base.statusTableName());

        IdentityTransferRunner.RollbackReport dry = new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER,
                new MemorySource(source), counted, new MemoryCheckpoint()).rollback(run.createdItems(), false);

        // 상태 테이블과 identity 테이블을 한 번씩 끝까지 읽는다. 계정 수(3)에 곱해지지 않는다.
        assertThat(calls.getOrDefault("scan", 0)).isEqualTo(2);
        assertThat(calls.getOrDefault("query", 0)).isZero();
        assertThat(dry.accountsTargeted()).isEqualTo(3);
    }

    @Test
    void itemWithoutAccountKeyThatNamesTheAccountInAnAttributeBlocksThatAccountsDelete() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION));
        // 런타임이 나중에 만든 것처럼, 키에는 계정 UUID가 없고 속성에만 있는 항목을 넣는다.
        client.putItem(PutItemRequest.builder().tableName(base.identityTableName()).item(Map.of(
                "pk", AttributeValue.builder().s("RT#late").build(),
                "sk", AttributeValue.builder().s("row").build(),
                "owner", AttributeValue.builder().s(IdentityTransferRunnerTest.ANN.toString()).build())).build());

        IdentityTransferRunner.RollbackReport applied = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(base.get(Table.IDENTITY, "RT#late", "row")).isPresent();
    }

    @Test
    void conditionOnlyCancelReturnsChangedWhileAnyOtherCancelReasonStopsWithoutDeleting() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget base = freshTarget();
        runner(new MemorySource(source), base, new MemoryCheckpoint()).run(Options.write(VERSION));
        List<MigratedItem> group = base.scanAccountGroups().get(IdentityTransferRunnerTest.ANN.toString());
        Map<String, MigratedItem> before = base.snapshot();
        List<String> codes = new ArrayList<>();
        TransactHook cancel = (request, real) -> {
            TransactionCanceledException e = TransactionCanceledException.builder()
                    .message("canceled")
                    .cancellationReasons(codes.stream().map(c -> CancellationReason.builder().code(c).build()).toList())
                    .build();
            throw e;
        };
        DynamoIdentityTransferTarget target = new DynamoIdentityTransferTarget(
                instrument(new HashMap<>(), cancel), base.identityTableName(), base.statusTableName());

        codes.clear();
        codes.addAll(List.of("ConditionalCheckFailed", "None", "ConditionalCheckFailed"));
        assertThat(target.deleteAccountGroupIfUnchanged(IdentityTransferRunnerTest.ANN.toString(), group)).isFalse();

        codes.clear();
        codes.addAll(List.of("ConditionalCheckFailed", "TransactionConflict"));
        assertThatThrownBy(() -> target.deleteAccountGroupIfUnchanged(IdentityTransferRunnerTest.ANN.toString(), group))
                .isInstanceOf(TransferException.class)
                .hasMessageNotContaining(IdentityTransferRunnerTest.ANN.toString());

        codes.clear();
        codes.addAll(List.of("ThrottlingError"));
        assertThatThrownBy(() -> target.deleteAccountGroupIfUnchanged(IdentityTransferRunnerTest.ANN.toString(), group))
                .isInstanceOf(TransferException.class);
        assertThat(base.snapshot()).isEqualTo(before);
    }

    @Test
    void requestTokenIsBoundedHashedPerOperationAndNeverContainsTheAccountId() {
        String accountId = IdentityTransferRunnerTest.ANN.toString();
        List<MigratedItem> group = List.of(new MigratedItem(Table.ACCOUNT_STATUS, accountId, null,
                Map.of("xferRunId", "run-1", "version", 0L)));
        String write = DynamoIdentityTransferTarget.requestToken('w', group);
        String delete = DynamoIdentityTransferTarget.requestToken('d', group);
        String otherRun = DynamoIdentityTransferTarget.requestToken('w', List.of(new MigratedItem(
                Table.ACCOUNT_STATUS, accountId, null, Map.of("xferRunId", "run-2", "version", 0L))));

        assertThat(write).hasSize(32).startsWith("w");
        assertThat(delete).hasSize(32).startsWith("d");
        assertThat(write).isEqualTo(DynamoIdentityTransferTarget.requestToken('w', group));
        assertThat(otherRun).isNotEqualTo(write);
        assertThat(write).doesNotContain(accountId.replace("-", "")).doesNotContain(accountId);
        assertThatThrownBy(() -> DynamoIdentityTransferTarget.requestToken('w', List.of(new MigratedItem(
                Table.ACCOUNT_STATUS, accountId, null, Map.of("version", 0L)))))
                .isInstanceOf(TransferException.class);
    }

    @Test
    void writeResponseLostStopsThenRerunSeesTheGroupAlreadyLoadedWithSameToken() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget base = freshTarget();
        List<String> tokens = new ArrayList<>();
        boolean[] lost = {true};
        // 첫 쓰기는 DynamoDB에 적용되고 응답만 잃는다.
        DynamoDbClient faulty = instrument(new HashMap<>(), (request, real) -> {
            tokens.add(request.clientRequestToken());
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (lost[0]) {
                lost[0] = false;
                throw SdkClientException.create("response lost after apply");
            }
            return response;
        });
        IdentityTransferRunner first = new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER,
                new MemorySource(source), new DynamoIdentityTransferTarget(faulty, base.identityTableName(),
                base.statusTableName()), new MemoryCheckpoint());

        assertThatThrownBy(() -> first.run(Options.write(VERSION))).isInstanceOf(TransferException.class);
        assertThat(tokens).hasSize(1);
        assertThat(tokens.get(0)).hasSize(32).doesNotContain(IdentityTransferRunnerTest.ANN.toString());

        // 재실행은 이미 적용된 묶음을 "이미 같음"으로 센다. 나머지 묶음은 새로 쓴다.
        IdentityTransferRunner.RunResult again = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION));
        assertThat(IdentityTransferRunnerTest.withoutRunMarkers(base.snapshot())).isEqualTo(expectedStore(source));
        assertThat(again.report().runId()).isNotBlank();
    }

    @Test
    void deleteResponseLostStopsThenRerunCountsTheDeletedAccountAsAlreadyAbsent() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION));
        boolean[] lost = {true};
        DynamoDbClient faulty = instrument(new HashMap<>(), (request, real) -> {
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (hasDelete(request) && lost[0]) {
                lost[0] = false;
                throw SdkClientException.create("response lost after apply");
            }
            return response;
        });
        IdentityTransferRunner first = new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER,
                new MemorySource(source), new DynamoIdentityTransferTarget(faulty, base.identityTableName(),
                base.statusTableName()), new MemoryCheckpoint());

        assertThatThrownBy(() -> first.rollback(run.createdItems(), true)).isInstanceOf(TransferException.class);
        // 첫 계정은 지워졌지만 결과를 확인하지 못했다. 재실행은 그 계정을 "이미 없음"으로, 나머지를 되돌린 것으로 센다.
        IdentityTransferRunner.RollbackReport again = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollback(run.createdItems(), true);
        assertThat(again.accountsAlreadyAbsent()).isEqualTo(1);
        assertThat(again.accountsTargeted()).isEqualTo(2);
        assertThat(base.snapshot()).isEmpty();
    }

}
