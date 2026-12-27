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
import com.ranikunlabs.platform.identity.migration.TransferTestFixtures.MemoryCheckpoint;
import com.ranikunlabs.platform.identity.migration.TransferTestFixtures.MemorySource;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.TransferTestFixtures.MemoryTarget;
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
        return new IdentityTransferRunner(TransferTestFixtures.KEYER, source, target, checkpoint);
    }

    /** 메모리 기준 결과(깨끗한 한 번 실행). 엔진 내용과 같아야 한다. */
    private static Map<String, MigratedItem> expectedStore(Snapshot source) {
        MemoryTarget clean = new MemoryTarget();
        new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source), clean,
                new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        return TransferTestFixtures.withoutRunMarkers(clean.store);
    }

    /** 첫 실행 목록(테스트용). 되돌리기는 점검 보고서를 보지 않으므로 빈 보고서를 쓴다. */
    private static IdentityTransferRunner.PreloadCheck firstRunCheck(List<MigratedItem> copies) {
        return new IdentityTransferRunner.PreloadCheck(new IdentityTransferRunner.PreloadCheckReport(
                false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
    }

    @Test
    void writeThenRerunOnRealEngineWritesOnceWithoutDuplicates() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();

        MemoryCheckpoint shared = new MemoryCheckpoint();
        RunResult first = runner(new MemorySource(source), target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(first.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(first.report().complete()).isTrue();
        assertThat(TransferTestFixtures.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
        Map<String, MigratedItem> afterFirst = target.snapshot();

        RunResult rerun = runner(new MemorySource(source), target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(rerun.report().count(Outcome.WRITTEN)).isZero();
        assertThat(rerun.report().count(Outcome.ALREADY_LOADED)).isEqualTo(3);
        assertThat(rerun.report().complete()).isTrue();
        assertThat(target.snapshot()).isEqualTo(afterFirst);
        assertThat(target.snapshot()).hasSize(17);
    }

    @Test
    void interruptedRunResumesOnRealEngineToTheSameStateAsCleanRun() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;

        assertThatThrownBy(() -> runner(new MemorySource(source), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.processed()).isEqualTo(1L);

        target.failWriteAt = -1;
        RunResult resumed = runner(new MemorySource(source), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(resumed.report().resumed()).isTrue();
        assertThat(resumed.report().readFromStart()).isFalse();
        assertThat(resumed.report().complete()).isTrue();
        assertThat(TransferTestFixtures.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
    }

    @Test
    void rollbackRemovesAccountGroupsOnRealEngineAndRewriteRestoresThem() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);
        assertThat(applied.accountsTargeted()).isEqualTo(3);
        assertThat(applied.itemsTargeted()).isEqualTo(17);
        assertThat(target.snapshot()).isEmpty();

        RunResult again = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(again.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(TransferTestFixtures.withoutRunMarkers(target.snapshot())).isEqualTo(expectedStore(source));
    }

    @Test
    void recheckOnRealEngineFindsOneMissingAndOneValueDifferenceAndWritesNothing() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(recheck(source, target).complete()).isTrue();

        // 값 차이 1건: 개수는 그대로 두고 BOB 상태의 version만 바꾼다.
        client.putItem(PutItemRequest.builder().tableName(statusTableName(target)).item(Map.of(
                "accountId", s(TransferTestFixtures.BOB.toString()),
                "accountStatus", s("INACTIVE"),
                "version", n(9L),
                "updatedAt", n(1_700_000_200L),
                "updatedAtMicros", n(1_700_000_200_000_000L),
                "devAiAccess", s("GRANTED"))).build());
        // 누락 1건: ANN의 PROFILE 항목을 지운다.
        client.deleteItem(DeleteItemRequest.builder().tableName(identityTableName(target))
                .key(Map.of("pk", s("ACCT#" + TransferTestFixtures.ANN), "sk", s("PROFILE"))).build());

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
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        // 조회와 검사가 끝난 뒤, 조건부 삭제 직전에 ANN 상태 값이 바뀐다. 조건식이 이를 막아야 한다.
        target.beforeDeleteTransact = () -> {
            client.putItem(PutItemRequest.builder().tableName(statusTableName(target)).item(Map.of(
                    "accountId", s(TransferTestFixtures.ANN.toString()),
                    "accountStatus", s("SUSPENDED"),
                    "version", n(7L),
                    "updatedAt", n(1_700_000_100L),
                    "updatedAtMicros", n(1_700_000_100_000_000L))).build());
            target.beforeDeleteTransact = () -> { };
        };

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        Map<String, MigratedItem> after = target.snapshot();
        assertThat(after).containsKey("ACCOUNT_STATUS|" + TransferTestFixtures.ANN + "|null");
        assertThat(after.get("ACCOUNT_STATUS|" + TransferTestFixtures.ANN + "|null").attribute("version")).isEqualTo(7L);
    }

    @Test
    void rollbackSkipsFinanceEntitlementChangedByMemberServiceAndDoesNotReviveIt() {
        Snapshot base = TransferTestFixtures.sample();
        List<ExternalRow> rows = new java.util.ArrayList<>(base.externals());
        rows.add(new ExternalRow(TransferTestFixtures.ANN, IdentityFinanceEntitlement.PROVIDER,
                TransferTestFixtures.ANN.toString(), 1_700_000_300_500_000L));
        Snapshot source = new Snapshot(base.accounts(), base.credentials(), rows);
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source), target,
                new MemoryCheckpoint(), IdentityTransferRunner.DEFAULT_MAX_GROUP_ITEMS,
                () -> IdentityFinanceEntitlement.RevocationList.complete(Map.of()));
        RunResult written = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String entitlementKey = "IDENTITY|ACCT#" + TransferTestFixtures.ANN + "|ENT#FINANCE_HARNESS";
        assertThat(target.snapshot()).containsKey(entitlementKey);
        // 회원 서비스가 조회와 삭제 사이에 자격을 회수로 바꾼다. 되돌리기는 이 계정을 건너뛰고 REVOKED를 되살리지 않는다.
        target.beforeDeleteTransact = () -> {
            client.putItem(PutItemRequest.builder().tableName(identityTableName(target)).item(Map.of(
                    "pk", s("ACCT#" + TransferTestFixtures.ANN), "sk", s("ENT#FINANCE_HARNESS"),
                    "state", s("REVOKED"), "revokedAt", n(1_700_000_400L), "grantedAt", n(1_700_000_300L),
                    "grantedAtMicros", n(1_700_000_300_500_000L), "source", s("finance-reference"))).build());
            target.beforeDeleteTransact = () -> { };
        };

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(target.snapshot().get(entitlementKey).attribute("state")).isEqualTo("REVOKED");
    }

    @Test
    void financeRowWithoutRevocationListIsRejectedWithReasonAndItsAccountWritesNothing() {
        Snapshot base = TransferTestFixtures.sample();
        List<ExternalRow> rows = new java.util.ArrayList<>(base.externals());
        rows.add(new ExternalRow(TransferTestFixtures.ANN, IdentityFinanceEntitlement.PROVIDER,
                TransferTestFixtures.ANN.toString(), 1_700_000_300_500_000L));
        Snapshot source = new Snapshot(base.accounts(), base.credentials(), rows);
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());

        RunResult result = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(result.report().complete()).isFalse();
        assertThat(result.report().results()).anySatisfy(a -> {
            assertThat(a.accountId()).isEqualTo(TransferTestFixtures.ANN);
            // 같은 계정의 google 외부 행은 기존 규칙대로 REJECTED_PARENT가 붙는다.
            assertThat(a.reasons()).contains("FINANCE_REVOCATION_UNKNOWN");
        });
        assertThat(target.snapshot().keySet()).noneMatch(k -> k.contains("ENT#FINANCE_HARNESS"));
    }

    @Test
    void rollbackRefusesWhenRevocationAttributeAppearsBetweenCheckAndDeleteOnRealEngine() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        IdentityTransferRunner r = runner(new MemorySource(source), target, new MemoryCheckpoint());
        RunResult written = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        // 조회 뒤 삭제 직전에 ANN 상태에 회수 속성이 붙는다(런타임 회수 경로). 조건식이 삭제를 막아야 한다.
        target.beforeDeleteTransact = () -> {
            client.updateItem(UpdateItemRequest.builder().tableName(statusTableName(target))
                    .key(Map.of("accountId", s(TransferTestFixtures.ANN.toString())))
                    .updateExpression("SET revokedAfter = :v")
                    .expressionAttributeValues(Map.of(":v", n(1_700_000_400L))).build());
            target.beforeDeleteTransact = () -> { };
        };

        IdentityTransferRunner.RollbackReport applied = r.rollback(written.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(target.snapshot()).containsKey("ACCOUNT_STATUS|" + TransferTestFixtures.ANN + "|null");
    }

    /** RPL-565 G-9: 사본 행이 있는 계정. 세 값이 같으면 식별 항목만 쓰고, 되돌리기는 식별 항목만 지우고 사본 행은 그대로 둔다. */
    @Test
    void copyRowAccountLoadsIdentityOnRealEngineAndRollbackKeepsTheCopyRow() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        MigratedItem planned = expectedStore(source).values().stream()
                .filter(i -> i.table() == Table.ACCOUNT_STATUS && TransferTestFixtures.BOB.toString().equals(i.pk()))
                .findFirst().orElseThrow();
        Map<String, AttributeValue> copy = new HashMap<>();
        planned.attributes().forEach((k, v) -> copy.put(k, v instanceof String str ? s(str) : n(((Number) v).longValue())));
        copy.put("accountId", s(TransferTestFixtures.BOB.toString()));
        copy.put("revokedAfter", n(1_700_000_300L));
        putRaw(statusTableName(target), copy);
        IdentityTransferRunner runner = runner(new MemorySource(source), target, new MemoryCheckpoint());

        RunResult result = runner.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(result.report().complete()).isTrue();
        MigratedItem profile = target.get(Table.IDENTITY, "ACCT#" + TransferTestFixtures.BOB, "PROFILE").orElseThrow();
        assertThat(profile.attribute("xferStatusOrigin")).isEqualTo("COPY");
        MigratedItem kept = target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.BOB.toString(), null).orElseThrow();
        assertThat(kept.has("xferRunId")).isFalse();
        assertThat(kept.attribute("revokedAfter")).isNotNull();

        IdentityTransferRunner.RollbackReport applied = runner.rollback(result.createdItems(), true);

        assertThat(applied.complete()).isTrue();
        assertThat(target.get(Table.IDENTITY, "ACCT#" + TransferTestFixtures.BOB, "PROFILE")).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.BOB.toString(), null)).contains(kept);
    }

    private static Snapshot withExternals(int count) {
        Snapshot base = TransferTestFixtures.sample();
        List<ExternalRow> externals = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            externals.add(new ExternalRow(TransferTestFixtures.ANN, "google", "synthetic-sub-" + i, 1_700_000_300_500_000L));
        }
        return new Snapshot(base.accounts(), base.credentials(), externals);
    }

    @Test
    void recoveryAfterProcessDeathRestoresTheRunsAccountsOnRealEngineWithPagedScans() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        RunResult written = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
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
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        RunResult written = runner(new MemorySource(source), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = String.valueOf(written.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                .findFirst().orElseThrow().attribute("xferRunId"));
        // 런타임 갱신을 흉내 낸다: 속성 단위 UpdateItem으로 version을 올린다(표식은 남는다).
        client.updateItem(UpdateItemRequest.builder().tableName(statusTableName(target))
                .key(Map.of("accountId", s(TransferTestFixtures.BOB.toString())))
                .updateExpression("SET #v = :v").expressionAttributeNames(Map.of("#v", "version"))
                .expressionAttributeValues(Map.of(":v", n(9L))).build());

        IdentityTransferRunner.RecoveryReport applied = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);

        assertThat(applied.rollback().accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(target.snapshot()).containsKey("ACCOUNT_STATUS|" + TransferTestFixtures.BOB + "|null");
    }

    @Test
    void groupOfNinetyNineItemsIsWrittenAndNinetyNinePlusTwoIsIsolatedBeforeAnyWrite() {
        // 계정 묶음 = 상태 1 + 식별 4 + 외부 계정당 2. 외부 47개면 99항목, 48개면 101항목이다.
        DynamoTransferTestTarget ok = freshTarget();
        RunResult fits = runner(new MemorySource(withExternals(47)), ok, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(fits.report().results().stream().filter(r -> r.accountId().equals(TransferTestFixtures.ANN))
                .findFirst().orElseThrow().outcome()).isEqualTo(Outcome.WRITTEN);
        assertThat(fits.createdItems().stream().filter(i -> IdentityTransferRunner.accountOf(i)
                .equals(TransferTestFixtures.ANN.toString())).count()).isEqualTo(99L);

        DynamoTransferTestTarget over = freshTarget();
        RunResult tooBig = runner(new MemorySource(withExternals(48)), over, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(tooBig.report().results().stream().filter(r -> r.accountId().equals(TransferTestFixtures.ANN))
                .findFirst().orElseThrow().reasons()).containsExactly("GROUP_TOO_LARGE");
        assertThat(over.snapshot().values().stream().noneMatch(i -> i.pk().contains(TransferTestFixtures.ANN.toString())
                || TransferTestFixtures.ANN.toString().equals(i.pk()))).isTrue();
    }

    private static RecheckReport recheck(Snapshot source, DynamoTransferTestTarget target) {
        return new IdentityFullRecheck(TransferTestFixtures.KEYER, new MemorySource(source), target).run(100);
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
        return instrument(calls, hook, null, null);
    }

    /** {@code beforeQuery}는 질의 전에, {@code failScans[0]}이 참이면 스캔 전에 불린다. 둘 다 null이면 그대로 넘긴다. */
    private static DynamoDbClient instrument(Map<String, Integer> calls, TransactHook hook,
                                             java.util.function.Consumer<software.amazon.awssdk.services.dynamodb.model.QueryRequest> beforeQuery,
                                             boolean[] failScans) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    calls.merge(name, 1, Integer::sum);
                    if ("transactWriteItems".equals(name) && hook != null) {
                        return hook.apply((TransactWriteItemsRequest) args[0], client);
                    }
                    if ("query".equals(name) && beforeQuery != null) {
                        beforeQuery.accept((software.amazon.awssdk.services.dynamodb.model.QueryRequest) args[0]);
                    }
                    if ("scan".equals(name) && failScans != null && failScans[0]) {
                        throw SdkClientException.create("injected scan failure");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** 계정 n개(외부 계정 없음). 계정마다 식별 항목 4개와 상태 항목 1개다. */
    private static Snapshot accounts(int n) {
        List<IdentityMigrationModel.AccountRow> accounts = new ArrayList<>();
        List<IdentityMigrationModel.CredentialRow> credentials = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID id = UUID.nameUUIDFromBytes(("synthetic-account-" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            accounts.add(new IdentityMigrationModel.AccountRow(id, "ACTIVE", "user" + i + "@example.test",
                    1_700_000_000_000_000L + i, 1_700_000_100_000_000L + i, 0L, null));
            credentials.add(new IdentityMigrationModel.CredentialRow(id, "login-" + i, "$2a$SYNTHETIC-HASH-" + i, 0L));
        }
        return new Snapshot(accounts, credentials, List.of());
    }

    /** 쓰기 요청이 이 계정의 삭제를 담고 있는지. 키가 계정 UUID이거나 ACCT#계정이면 참이다. */
    private static boolean deletesAccount(TransactWriteItemsRequest request, String accountId) {
        return request.transactItems().stream().filter(a -> a.delete() != null).anyMatch(a -> a.delete().key().values().stream()
                .anyMatch(v -> accountId.equals(v.s()) || ("ACCT#" + accountId).equals(v.s())));
    }

    private static boolean hasDelete(TransactWriteItemsRequest request) {
        return request.transactItems().stream().anyMatch(a -> a.delete() != null);
    }

    @Test
    void readsScanEachTableOnceForTheWholeRollbackNotOncePerAccount() {
        Snapshot source = TransferTestFixtures.sample(); // 계정 3개
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, Integer> calls = new HashMap<>();
        DynamoIdentityTransferTarget counted = new DynamoIdentityTransferTarget(
                instrument(calls, null), base.identityTableName(), base.statusTableName());

        IdentityTransferRunner.RollbackReport dry = new IdentityTransferRunner(TransferTestFixtures.KEYER,
                new MemorySource(source), counted, new MemoryCheckpoint()).rollback(run.createdItems(), false);

        // 상태 테이블과 identity 테이블을 한 번씩 끝까지 읽는다. 계정 수(3)에 곱해지지 않는다.
        assertThat(calls.getOrDefault("scan", 0)).isEqualTo(2);
        assertThat(calls.getOrDefault("query", 0)).isZero();
        assertThat(dry.accountsTargeted()).isEqualTo(3);
    }

    @Test
    void itemWithoutAccountKeyThatNamesTheAccountInAnAttributeBlocksThatAccountsDelete() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        // 런타임이 나중에 만든 것처럼, 키에는 계정 UUID가 없고 속성에만 있는 항목을 넣는다.
        client.putItem(PutItemRequest.builder().tableName(base.identityTableName()).item(Map.of(
                "pk", AttributeValue.builder().s("RT#late").build(),
                "sk", AttributeValue.builder().s("row").build(),
                "owner", AttributeValue.builder().s(TransferTestFixtures.ANN.toString()).build())).build());

        IdentityTransferRunner.RollbackReport applied = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(base.get(Table.IDENTITY, "RT#late", "row")).isPresent();
    }

    @Test
    void conditionOnlyCancelReturnsChangedWhileAnyOtherCancelReasonStopsWithoutDeleting() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        runner(new MemorySource(source), base, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        List<MigratedItem> group = base.scanAccountGroups().get(TransferTestFixtures.ANN.toString());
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
        assertThat(target.deleteAccountGroupIfUnchanged(TransferTestFixtures.ANN.toString(), group)).isFalse();

        codes.clear();
        codes.addAll(List.of("ConditionalCheckFailed", "TransactionConflict"));
        assertThatThrownBy(() -> target.deleteAccountGroupIfUnchanged(TransferTestFixtures.ANN.toString(), group))
                .isInstanceOf(TransferException.class)
                .hasMessageNotContaining(TransferTestFixtures.ANN.toString());

        codes.clear();
        codes.addAll(List.of("ThrottlingError"));
        assertThatThrownBy(() -> target.deleteAccountGroupIfUnchanged(TransferTestFixtures.ANN.toString(), group))
                .isInstanceOf(TransferException.class);
        assertThat(base.snapshot()).isEqualTo(before);
    }

    @Test
    void requestTokenIsBoundedHashedPerOperationAndNeverContainsTheAccountId() {
        String accountId = TransferTestFixtures.ANN.toString();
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
        Snapshot source = TransferTestFixtures.sample();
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
        MemoryCheckpoint cp = new MemoryCheckpoint();
        IdentityTransferRunner first = new IdentityTransferRunner(TransferTestFixtures.KEYER,
                new MemorySource(source), new DynamoIdentityTransferTarget(faulty, base.identityTableName(),
                base.statusTableName()), cp);

        assertThatThrownBy(() -> first.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()))).isInstanceOf(TransferException.class);
        assertThat(tokens).hasSize(1);
        assertThat(tokens.get(0)).hasSize(32).doesNotContain(TransferTestFixtures.ANN.toString());

        // 재실행은 이미 적용된 묶음을 "이미 같음"으로 센다. 나머지 묶음은 새로 쓴다.
        IdentityTransferRunner.RunResult again = runner(new MemorySource(source), base, cp)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(TransferTestFixtures.withoutRunMarkers(base.snapshot())).isEqualTo(expectedStore(source));
        assertThat(again.report().runId()).isNotBlank();
    }

    @Test
    void deleteResponseLostStopsThenRerunCountsTheDeletedAccountAsAlreadyAbsent() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        boolean[] lost = {true};
        DynamoDbClient faulty = instrument(new HashMap<>(), (request, real) -> {
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (hasDelete(request) && lost[0]) {
                lost[0] = false;
                throw SdkClientException.create("response lost after apply");
            }
            return response;
        });
        IdentityTransferRunner first = new IdentityTransferRunner(TransferTestFixtures.KEYER,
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


    // ---- RPL-601 삭제 틈: 삭제 직전 ACCT# 구역 재조회와 끝난 뒤 확인 스캔 ----

    private static String annId() {
        return TransferTestFixtures.ANN.toString();
    }

    private static void putRaw(String table, Map<String, AttributeValue> item) {
        client.putItem(PutItemRequest.builder().tableName(table).item(item).build());
    }

    private static AttributeValue sv(String value) {
        return AttributeValue.builder().s(value).build();
    }

    @Test
    void newAcctZoneItemAfterScanBlocksThatAccountsDeleteAndNothingIsDeleted() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        boolean[] inserted = {false};
        // 스캔이 끝난 뒤, 삭제 직전 구역 재조회 전에 ANN의 ACCT# 구역에 새 항목이 생긴다.
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            // 스캔 뒤 삭제 직전: 삭제 트랜잭션이 먼저 오면 그 앞에 넣는다.
            if (!inserted[0] && deletesAccount(request, annId())) {
                inserted[0] = true;
                putRaw(base.identityTableName(), Map.of(
                    "pk", sv("ACCT#" + annId()), "sk", sv("EXT#late"), "provider", sv("apple")));
            }
            return real.transactWriteItems(request);
        }, request -> {
            // 스캔 뒤 삭제 직전: 구역 재조회가 먼저 오면 그 앞에 넣는다.
            if (!inserted[0] && ("ACCT#" + annId()).equals(request.expressionAttributeValues().get(":pk").s())) {
                inserted[0] = true;
                putRaw(base.identityTableName(), Map.of(
                    "pk", sv("ACCT#" + annId()), "sk", sv("EXT#late"), "provider", sv("apple")));
            }
        }, null);
        IdentityTransferRunner.RollbackReport applied = new IdentityTransferRunner(TransferTestFixtures.KEYER,
                new MemorySource(source), new DynamoIdentityTransferTarget(hooked, base.identityTableName(),
                base.statusTableName()), new MemoryCheckpoint()).rollback(run.createdItems(), true);

        assertThat(inserted[0]).isTrue();
        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(applied.accountsWithLeftoverItems()).isZero();
        // ANN의 상태 항목은 그대로 남는다(지우지 않았다). 새 ACCT# 항목도 남는다.
        assertThat(base.get(Table.ACCOUNT_STATUS, annId(), null)).isPresent();
        assertThat(base.get(Table.IDENTITY, "ACCT#" + annId(), "EXT#late")).isPresent();
    }

    @Test
    void keylessItemAddedAfterScanIsNotBlockedButIsFoundAfterTheRunAndNotReportedComplete() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = TransferTestFixtures.runIdOf(run);
        boolean[] inserted = {false};
        // 키에 계정이 없고 속성에만 계정 UUID가 있는 항목이 스캔 뒤에 생긴다. ACCT# 구역 검사로는 보이지 않는다.
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            // 스캔 뒤 삭제 직전: 삭제 트랜잭션이 먼저 오면 그 앞에 넣는다.
            if (!inserted[0] && deletesAccount(request, annId())) {
                inserted[0] = true;
                putRaw(base.identityTableName(), Map.of(
                    "pk", sv("RT#late"), "sk", sv("row"), "owner", sv(annId())));
            }
            return real.transactWriteItems(request);
        }, request -> {
            // 스캔 뒤 삭제 직전: 구역 재조회가 먼저 오면 그 앞에 넣는다.
            if (!inserted[0] && ("ACCT#" + annId()).equals(request.expressionAttributeValues().get(":pk").s())) {
                inserted[0] = true;
                putRaw(base.identityTableName(), Map.of(
                    "pk", sv("RT#late"), "sk", sv("row"), "owner", sv(annId())));
            }
        }, null);
        IdentityTransferRunner.RollbackReport applied = new IdentityTransferRunner(TransferTestFixtures.KEYER,
                new MemorySource(source), new DynamoIdentityTransferTarget(hooked, base.identityTableName(),
                base.statusTableName()), new MemoryCheckpoint()).rollback(run.createdItems(), true);

        assertThat(inserted[0]).isTrue();
        // 막지 못한다: ANN은 지워진다. 끝난 뒤 확인 스캔이 남은 항목을 찾아 건수로만 보고한다.
        assertThat(applied.accountsTargeted()).isEqualTo(3);
        assertThat(applied.accountsWithLeftoverItems()).isEqualTo(1);
        assertThat(base.get(Table.IDENTITY, "RT#late", "row")).isPresent(); // 찾은 항목은 지우지 않는다.
        assertThat(base.get(Table.ACCOUNT_STATUS, annId(), null)).isEmpty();
        // 완료로 보지 않는다.
        IdentityTransferRunner.RecoveryReport recovery = new IdentityTransferRunner.RecoveryReport(
                1, 0, 0, applied);
        assertThat(recovery.fullyRolledBack()).isFalse();
        assertThat(runId).isNotBlank();
    }

    @Test
    void postApplyScanFailureStopsWithoutReportingCompleteAndSaysSomeAccountsWereAlreadyDeleted() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        boolean[] failScans = {false};
        // 첫 삭제가 적용된 뒤 확인 스캔이 실패하게 한다.
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (hasDelete(request)) {
                failScans[0] = true;
            }
            return response;
        }, null, failScans);

        assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source),
                new DynamoIdentityTransferTarget(hooked, base.identityTableName(), base.statusTableName()),
                new MemoryCheckpoint()).rollback(run.createdItems(), true))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("지운")
                .hasMessageContaining("완료로 보고하지 않는다")
                .hasMessageNotContaining(annId());
        // 지운 계정이 실제로 있다(확인 스캔 실패는 되돌리기를 취소하지 않는다).
        assertThat(base.snapshot().size()).isLessThan(17);
    }

    @Test
    void scanCountIsTheSameForThreeAndTenAccounts() {
        int[] counts = new int[2];
        int index = 0;
        for (Snapshot source : List.of(TransferTestFixtures.sample(), accounts(10))) {
            DynamoTransferTestTarget base = freshTarget();
            IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                    .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
            Map<String, Integer> calls = new HashMap<>();
            DynamoIdentityTransferTarget counted = new DynamoIdentityTransferTarget(
                    instrument(calls, null), base.identityTableName(), base.statusTableName());
            new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source), counted,
                    new MemoryCheckpoint()).rollback(run.createdItems(), true);
            counts[index++] = calls.getOrDefault("scan", 0);
        }
        // 계정 수와 무관하게 스캔 횟수가 같다(두 테이블 x 되돌리기 전후 2회).
        assertThat(counts[1]).isEqualTo(counts[0]);
        assertThat(counts[0]).isEqualTo(4);
    }


    // ---- RPL-601 F-A·F-D: 앞 되돌리기의 잔여 항목, 빈 취소 원인, 계정 두 개를 가진 항목 ----

    private static CancellationReason reason(String code) {
        return CancellationReason.builder().code(code).build();
    }

    @Test
    void rerunAfterPartialRollbackStillFindsLeftoverOfAnAccountDeletedBeforeTheStopAndIsNotComplete() {
        Snapshot source = TransferTestFixtures.sample(); // ANN, BOB, CAROL
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String bob = TransferTestFixtures.BOB.toString();
        boolean[] leftover = {false};
        // ANN을 지운 뒤 K를 남긴다(K는 ANN의 UUID를 속성에만 가진다). BOB의 삭제는 SDK 예외로 끊긴다.
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            if (deletesAccount(request, bob)) {
                throw SdkClientException.create("injected delete failure");
            }
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (!leftover[0] && deletesAccount(request, annId())) {
                leftover[0] = true;
                putRaw(base.identityTableName(), Map.of("pk", sv("LEFTOVER#K"), "sk", sv("K"), "ref", sv(annId())));
            }
            return response;
        }, null, null);
        DynamoIdentityTransferTarget hookedTarget = new DynamoIdentityTransferTarget(hooked,
                base.identityTableName(), base.statusTableName());
        assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source),
                hookedTarget, new MemoryCheckpoint()).rollback(run.createdItems(), true))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("이미 1개 계정을 지웠다")
                .hasMessageContaining("남은 항목이 있는 계정 1개")
                .hasMessageNotContaining(annId())
                .hasMessageNotContaining(bob);
        assertThat(leftover[0]).isTrue();

        // 재실행: ANN은 상태 항목이 없어 표식 후보가 아니다. 그래도 원천에 있으므로 K가 잡혀 완료가 아니어야 한다.
        IdentityTransferRunner.RecoveryReport rerun = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackRun(run.report().runId(), new MemorySource(source), 2, true);
        assertThat(rerun.rollback().accountsWithLeftoverItems()).isEqualTo(1);
        assertThat(rerun.rollback().complete()).isFalse();
        assertThat(rerun.fullyRolledBack()).isFalse();
    }

    @Test
    void zeroMarkerRollbackRunWithLeftoverItemSaysTheCountAndIsNotASuccess() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = run.report().runId();
        runner(new MemorySource(source), base, new MemoryCheckpoint()).rollback(run.createdItems(), true);
        // 상태 항목 없이 ANN을 가리키는 항목만 남긴다. 이제 이 실행 표식 계정은 0건이다.
        putRaw(base.identityTableName(), Map.of("pk", sv("LEFTOVER#K"), "sk", sv("K"), "ref", sv(annId())));
        assertThatThrownBy(() -> runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("상태 항목 없이 남은 항목이 있는 원천 계정이 1개")
                .hasMessageNotContaining(annId());
    }

    @Test
    void itemNamingTwoAccountsIsGroupedUnderBothAccounts() {
        DynamoTransferTestTarget base = freshTarget();
        putRaw(base.identityTableName(), Map.of("pk", sv("LINK#shared"), "sk", sv("L"),
                "first", sv(annId()), "second", sv(TransferTestFixtures.BOB.toString())));
        Map<String, List<MigratedItem>> groups = base.scanAccountGroups();
        assertThat(groups.get(annId())).hasSize(1);
        assertThat(groups.get(TransferTestFixtures.BOB.toString())).hasSize(1);
    }

    @Test
    void cancelReasonListThatIsEmptyOrAllNoneIsNotTreatedAsConditionFailure() {
        assertThat(DynamoIdentityTransferTarget.onlyConditionFailures(TransactionCanceledException.builder()
                .message("x").cancellationReasons(List.of()).build())).isFalse();
        assertThat(DynamoIdentityTransferTarget.onlyConditionFailures(TransactionCanceledException.builder()
                .message("x").cancellationReasons(List.of(reason("None"), reason("None"))).build())).isFalse();
        assertThat(DynamoIdentityTransferTarget.onlyConditionFailures(TransactionCanceledException.builder()
                .message("x").cancellationReasons(List.of(reason("None"), reason("ConditionalCheckFailed"))).build())).isTrue();
    }

    // ---- RPL-601 M1: 남은 항목 판정은 그 계정 자신의 상태 항목만 "상태 있음"으로 본다 ----

    @Test
    void leftoverOfADeletedAccountIsCountedEvenWhenAnotherAccountsStatusItemNamesItsUuid() {
        Snapshot source = TransferTestFixtures.sample(); // ANN, BOB, CAROL
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String bob = TransferTestFixtures.BOB.toString();
        boolean[] leftover = {false};
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            if (deletesAccount(request, bob)) {
                throw SdkClientException.create("injected delete failure");
            }
            TransactWriteItemsResponse response = real.transactWriteItems(request);
            if (!leftover[0] && deletesAccount(request, annId())) {
                leftover[0] = true;
                putRaw(base.identityTableName(), Map.of("pk", sv("LEFTOVER#K"), "sk", sv("K"), "ref", sv(annId())));
            }
            return response;
        }, null, null);
        assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source),
                new DynamoIdentityTransferTarget(hooked, base.identityTableName(), base.statusTableName()),
                new MemoryCheckpoint()).rollback(run.createdItems(), true))
                .isInstanceOf(TransferException.class);
        assertThat(leftover[0]).isTrue();
        // BOB의 상태 항목 속성에 ANN의 UUID를 넣는다. BOB은 바뀐 것으로 건너뛰고, ANN 묶음에 BOB의 상태 항목이 섞인다.
        client.updateItem(UpdateItemRequest.builder().tableName(base.statusTableName())
                .key(Map.of("accountId", sv(bob)))
                .updateExpression("SET peerRef = :a")
                .expressionAttributeValues(Map.of(":a", sv(annId()))).build());
        IdentityTransferRunner.RecoveryReport rerun = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackRun(run.report().runId(), new MemorySource(source), 2, true);
        assertThat(rerun.rollback().accountsWithLeftoverItems()).isEqualTo(1);
        assertThat(rerun.fullyRolledBack()).isFalse();
    }

    // ---- RPL-601 M2: 실제 삭제 경로에서 SDK 오류 문구에 든 값이 오류 메시지에 나오지 않는다 ----

    @Test
    void sdkErrorTextWithPersonalValuesDoesNotReachTheDeleteFailureMessage() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String leak = "email probe.person@example.test account " + annId() + " conn jdbc:postgresql://probe_user:probe_pw@db.example.test/identity";
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            if (deletesAccount(request, annId())) {
                throw SdkClientException.create(leak);
            }
            return real.transactWriteItems(request);
        }, null, null);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> new IdentityTransferRunner(
                TransferTestFixtures.KEYER, new MemorySource(source), new DynamoIdentityTransferTarget(hooked,
                base.identityTableName(), base.statusTableName()), new MemoryCheckpoint()).rollback(run.createdItems(), true));
        assertThat(thrown).isInstanceOf(TransferException.class).hasMessageContaining("SdkClientException");
        java.io.StringWriter sw = new java.io.StringWriter();
        thrown.printStackTrace(new java.io.PrintWriter(sw));
        assertThat(thrown.toString() + sw).doesNotContain("probe.person").doesNotContain(annId())
                .doesNotContain("probe_pw");
        assertThat(thrown.getCause()).isNull();
        assertThat(thrown.getSuppressed()).isEmpty();
    }

    // ---- RPL-565 T12: 원천 PostgreSQL(읽기 전용) -> DynamoDB Local -> 되돌리기 왕복 ----

    /** 왕복 뒤 기대 이메일(리터럴). BOB 원천 "  Bob@Example.TEST "는 적재 때 정규화되어 "bob@example.test"가 된다. */
    private static String expectedEmailAfterRoundTrip(UUID id) {
        return switch (id.toString()) {
            case "11111111-1111-4111-8111-111111111111" -> "ann@example.test";
            case "22222222-2222-4222-8222-222222222222" -> "bob@example.test";
            case "33333333-3333-4333-8333-333333333333" -> "carol@example.test";
            default -> throw new AssertionError("샘플에 없는 계정");
        };
    }

    @Test
    void roundTripFromPostgresSourceThroughDynamoLocalAndRollback() throws Exception {
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            String db = pg.createDatabase("source_roundtrip");
            pg.migrate(db, null);
            Snapshot seeded = TransferTestFixtures.sample();
            pg.seed(db, seeded);
            DynamoTransferTestTarget base = freshTarget();
            try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config(db), pg.profile())) {
                RunResult run = new IdentityTransferRunner(TransferTestFixtures.KEYER, source, base,
                        new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
                // 적재 보고서: 원천을 끝까지 읽었고, 세 계정 모두 쓰였고, 거절·건너뜀이 없다.
                assertThat(run.report().reachedEnd()).isTrue();
                // 실행 보고서의 완료 판정(Report.complete): 총수 일치, 원천 변경 없음, 실패 없음.
                assertThat(run.report().complete()).isTrue();
                // 시험 전제: 원천 BOB 이메일은 공백과 대문자를 포함한다(적재 때 정규화된다).
                assertThat(seeded.accounts()).anyMatch(a -> "  Bob@Example.TEST ".equals(a.primaryEmail()));
                assertThat(run.report().results()).hasSize(3)
                        .allMatch(r -> r.outcome() == IdentityTransferRunner.Outcome.WRITTEN);
                assertThat(base.snapshot()).hasSize(17);
                // 역변환: 대상 항목을 원천 형태로 되돌리면 끝까지 읽은 원천 값과 필드까지 같다.
                IdentityReverseItemConverter.ReverseResult back = new IdentityReverseItemConverter()
                        .reverse(run.createdItems());
                assertThat(back.passed()).isTrue();
                // 필드 단위 비교(AccountRow.toString은 값을 가리므로 튜플로 비교한다).
                // 이메일은 이관 시 정규화된다(trim·NFC·소문자). 되돌린 값은 정규화된 원천 값과 같아야 한다.
                assertThat(back.snapshot().accounts().stream().map(a -> List.of(a.id(), a.status(), a.primaryEmail(),
                        a.createdAtMicros(), a.updatedAtMicros(), a.version(), String.valueOf(a.devAiAccess()))).toList())
                        .containsExactlyInAnyOrderElementsOf(seeded.accounts().stream().map(a -> List.of(a.id(), a.status(),
                                expectedEmailAfterRoundTrip(a.id()), a.createdAtMicros(), a.updatedAtMicros(),
                                a.version(), String.valueOf(a.devAiAccess()))).toList());
                assertThat(back.snapshot().credentials()).containsExactlyInAnyOrderElementsOf(seeded.credentials());
                assertThat(back.snapshot().externals()).containsExactlyInAnyOrderElementsOf(seeded.externals());
                IdentityTransferRunner.RollbackReport rolled = new IdentityTransferRunner(TransferTestFixtures.KEYER,
                        source, base, new MemoryCheckpoint()).rollback(run.createdItems(), true);
                assertThat(rolled.accountsTargeted()).isEqualTo(3);
                assertThat(rolled.complete()).isTrue();
                assertThat(base.snapshot()).isEmpty();
            }
        }
    }
    /** RPL-565: 한 쌍의 표에 묶인 체크포인트는 같은 원천이라도 빈 다른 표 쌍으로 재개할 수 없다(쓰기 0건, 거절). */
    @Test
    void checkpointBoundToOneTablePairCannotResumeOntoAnotherEmptyPair() throws Exception {
        try (PostgresSourceFixture pg = new PostgresSourceFixture()) {
            String db = pg.createDatabase("source_bind");
            pg.migrate(db, null);
            pg.seed(db, TransferTestFixtures.sample());
            TransferTestFixtures.MemoryCheckpoint checkpoint = new TransferTestFixtures.MemoryCheckpoint();
            DynamoTransferTestTarget first = freshTarget();
            DynamoTransferTestTarget second = freshTarget();
            try (JdbcIdentitySource source = JdbcIdentitySource.open(pg.config(db), pg.profile())) {
                new IdentityTransferRunner(TransferTestFixtures.KEYER, source, first, checkpoint)
                        .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
                assertThat(first.snapshot()).hasSize(17);
                assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, source, second,
                        checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()))).isInstanceOf(TransferException.class);
                assertThat(second.snapshot()).isEmpty();
            }
        }
    }

    @Test
    void g1RoundTripInterruptedRunThenResumedRunThenWholeRollbackIsCompleteOnRealEngine() {
        Snapshot source = TransferTestFixtures.sample(); // ANN, BOB, CAROL
        DynamoTransferTestTarget base = freshTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        int[] writes = {0};
        // R1: 두 번째 쓰기 요청에서 끊는다. 실행 id 목록은 체크포인트에 먼저 남아 있어야 한다.
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            if (++writes[0] == 2) {
                throw SdkClientException.create("injected write failure");
            }
            return real.transactWriteItems(request);
        }, null, null);
        DynamoIdentityTransferTarget hookedTarget = new DynamoIdentityTransferTarget(hooked,
                base.identityTableName(), base.statusTableName());
        assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source),
                hookedTarget, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        List<String> ids = new java.util.ArrayList<>(checkpoint.saved.runIds());
        assertThat(ids).hasSize(1);

        // R2: 같은 체크포인트로 이어 한다. 끝난 뒤 이 실행 id를 목록에 붙인다.
        IdentityTransferRunner.RunResult resumed = runner(new MemorySource(source), base, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(resumed.report().resumed()).isTrue();
        ids.add(resumed.report().runId());

        // 전체 되돌리기: 목록으로 두 실행이 쓴 것을 모두 지우고, 원천 전체 확인과 판정을 한다.
        IdentityTransferRunner.WholeRollbackReport report = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackAllRuns(ids, firstRunCheck(MemoryCheckpoint.storedFirstRunCopies(ids)), new MemorySource(source), 2, true, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.reasons()).isEmpty();
        assertThat(base.scanAccountGroups()).isEmpty();

        // 같은 입력으로 다시 해도 같은 판정이다.
        IdentityTransferRunner.WholeRollbackReport again = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackAllRuns(ids, firstRunCheck(List.of()), new MemorySource(source), 2, true, true);
        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
    }

    @Test
    void g1RollbackRunWithMixedCopyAndCreatedAccountsDeletesOnlyTheRunItemsOnRealEngine() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        MigratedItem planned = expectedStore(source).values().stream()
                .filter(i -> i.table() == Table.ACCOUNT_STATUS && TransferTestFixtures.BOB.toString().equals(i.pk()))
                .findFirst().orElseThrow();
        Map<String, AttributeValue> copy = new HashMap<>();
        planned.attributes().forEach((k, v) -> copy.put(k, v instanceof String str ? s(str) : n(((Number) v).longValue())));
        copy.put("accountId", s(TransferTestFixtures.BOB.toString()));
        putRaw(statusTableName(target), copy);
        MigratedItem kept = target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.BOB.toString(), null).orElseThrow();
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(run.report().complete()).isTrue();

        IdentityTransferRunner.RecoveryReport report = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackRun(run.report().runId(), new MemorySource(source), 2, true);

        assertThat(report.accountsWithMarker()).isEqualTo(3);
        assertThat(report.fullyRolledBack()).isTrue();
        assertThat(target.get(Table.IDENTITY, "ACCT#" + TransferTestFixtures.BOB, "PROFILE")).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.ANN.toString(), null)).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.CAROL.toString(), null)).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, TransferTestFixtures.BOB.toString(), null)).contains(kept);
    }

    @Test
    void r2Major1RtRowOfCopyAccountLeftOnRealEngineIsIncompleteOnFirstAndSecondRun() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget target = freshTarget();
        MigratedItem planned = expectedStore(source).values().stream()
                .filter(i -> i.table() == Table.ACCOUNT_STATUS && TransferTestFixtures.BOB.toString().equals(i.pk()))
                .findFirst().orElseThrow();
        Map<String, AttributeValue> copy = new HashMap<>();
        planned.attributes().forEach((k, v) -> copy.put(k, v instanceof String str ? s(str) : n(((Number) v).longValue())));
        copy.put("accountId", s(TransferTestFixtures.BOB.toString()));
        putRaw(statusTableName(target), copy);
        IdentityTransferRunner.RunResult run = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String bob = TransferTestFixtures.BOB.toString();
        // 되돌리기 중 로그인이 만든 것을 흉내 낸다: BOB 소속 RT# 항목이 계정 구역 밖에 남는다.
        putRaw(target.identityTableName(), Map.of("pk", sv("RT#LEFT"), "sk", sv("RT"), "accountId", sv(bob)));

        IdentityTransferRunner.WholeRollbackReport first = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(run.report().runId()), firstRunCheck(MemoryCheckpoint.storedFirstRunCopies(List.of(run.report().runId()))), new MemorySource(source), 2, true, true);
        IdentityTransferRunner.WholeRollbackReport second = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(run.report().runId()), firstRunCheck(MemoryCheckpoint.storedFirstRunCopies(List.of(run.report().runId()))), new MemorySource(source), 2, true, true);

        assertThat(first.complete()).isFalse();
        assertThat(first.reasons()).contains("ACCOUNT_ITEMS_LEFT");
        assertThat(second.complete()).isFalse();
        assertThat(second.reasons()).contains("ACCOUNT_ITEMS_LEFT");
        assertThat(target.get(Table.IDENTITY, "RT#LEFT", "RT")).isPresent();
    }

    @Test
    void r2Note4RealR1ThenOnlyR2OnRealEngineIsIncompleteAndKeepsR1Items() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        int[] writes = {0};
        DynamoDbClient hooked = instrument(new HashMap<>(), (request, real) -> {
            if (++writes[0] == 2) {
                throw SdkClientException.create("injected write failure");
            }
            return real.transactWriteItems(request);
        }, null, null);
        DynamoIdentityTransferTarget hookedTarget = new DynamoIdentityTransferTarget(hooked,
                base.identityTableName(), base.statusTableName());
        assertThatThrownBy(() -> new IdentityTransferRunner(TransferTestFixtures.KEYER, new MemorySource(source),
                hookedTarget, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        IdentityTransferRunner.RunResult resumed = runner(new MemorySource(source), base, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String second = resumed.report().runId();

        IdentityTransferRunner.WholeRollbackReport report = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(second), firstRunCheck(MemoryCheckpoint.storedFirstRunCopies(List.of(second))), new MemorySource(source), 2, true, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("MARKER_OUTSIDE_LIST");
        assertThat(base.scanAccountGroups().values().stream().flatMap(List::stream)
                .anyMatch(i -> i.attribute("xferRunId") != null)).isTrue();
    }

    @Test
    void a_minor1UnrelatedAccountRevokePendingRecordDoesNotBlockWholeRollbackOnRealEngine() {
        Snapshot source = TransferTestFixtures.sample();
        DynamoTransferTestTarget base = freshTarget();
        String runId = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())).report().runId();
        // 원천에 없는 계정의 철회 대기 기록. 실제 대상은 이 키의 UUID로 그 계정 묶음을 만든다.
        UUID unrelated = UUID.fromString("44444444-4444-4444-8444-444444444444");
        putRaw(base.identityTableName(), Map.of("pk", sv("REVOKE_PENDING#" + unrelated), "sk", sv("REVOKE"),
                "createdAt", sv("1")));

        IdentityTransferRunner.WholeRollbackReport report = runner(new MemorySource(source), base, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(runId), firstRunCheck(MemoryCheckpoint.storedFirstRunCopies(List.of(runId))), new MemorySource(source), 2, true, true);

        assertThat(report.reasons()).doesNotContain("UNKNOWN_OWNER_ITEM");
        assertThat(report.complete()).isTrue();
        assertThat(base.scanAccountGroups().values().stream().flatMap(List::stream)
                .anyMatch(i -> ("REVOKE_PENDING#" + unrelated).equals(i.pk()))).isTrue();
    }

    @Test
    void g4PreloadCheckBothReproductionsStopOnRealEngineWithCountsOnly() {
        Snapshot source = TransferTestFixtures.sample();
        // 재현 1: 준비용 테이블에 원천과 무관한 계정 번호 없는 항목. 첫 실행 검사가 걸러야 한다.
        DynamoTransferTestTarget keylessTarget = freshTarget();
        putRaw(keylessTarget.identityTableName(), Map.of("pk", sv("OTHER#KEYLESS"), "sk", sv("NOTE"), "note", sv("x")));
        IdentityTransferRunner.PreloadCheckReport keyless = runner(new MemorySource(source), keylessTarget,
                new MemoryCheckpoint()).preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();
        assertThat(keyless.stagingLeftover()).isEqualTo(1L);
        assertThat(keyless.keylessItems()).isEqualTo(1L);
        assertThat(keyless.reasons()).containsExactly("STAGING_NOT_EMPTY");
        assertThat(keyless.toString()).doesNotContain("OTHER#KEYLESS");
        assertThat(keylessTarget.snapshot()).hasSize(1); // 검사는 아무것도 쓰지 않는다. 넣은 항목 하나만 있다.

        // 재현 2: 원천에 없는 계정의 xferRunId 표식 항목. 적재 전 표식 검사가 걸러야 한다.
        DynamoTransferTestTarget markerTarget = freshTarget();
        UUID unrelated = UUID.fromString("55555555-5555-4555-8555-555555555555");
        putRaw(markerTarget.identityTableName(), Map.of("pk", sv("OTHER#MARK"), "sk", sv("X"),
                "accountId", sv(unrelated.toString()), "xferRunId", sv("old-run")));
        IdentityTransferRunner.PreloadCheckReport marker = runner(new MemorySource(source), markerTarget,
                new MemoryCheckpoint()).preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();
        assertThat(marker.runMarkerItems()).isEqualTo(1L);
        assertThat(marker.reasons()).contains("RUN_MARKER_PRESENT");
        assertThat(marker.clear()).isFalse();
        assertThat(markerTarget.scanAccountGroups().values().stream().flatMap(List::stream)
                .anyMatch(i -> i.attribute("xferRunId") != null)).isTrue();
    }

    @Test
    void g4MixedCopyAndNoCopyAccountsCheckLoadAndWholeRollbackCompleteOnRealEngine() {
        Snapshot source = TransferTestFixtures.sample(); // ANN(사본 없음), BOB(사본 있음), CAROL(사본 없음)
        DynamoTransferTestTarget target = freshTarget();
        MigratedItem planned = expectedStore(source).values().stream()
                .filter(i -> i.table() == Table.ACCOUNT_STATUS && TransferTestFixtures.BOB.toString().equals(i.pk()))
                .findFirst().orElseThrow();
        Map<String, AttributeValue> copy = new HashMap<>();
        planned.attributes().forEach((k, v) -> copy.put(k, v instanceof String str ? s(str) : n(((Number) v).longValue())));
        copy.put("accountId", s(TransferTestFixtures.BOB.toString()));
        copy.put("revokedAfter", n(1_700_000_300L));
        putRaw(statusTableName(target), copy);
        // 원천에 없는 계정의 사본 행(대상에만 있다)
        UUID onlyTarget = UUID.fromString("66666666-6666-4666-8666-666666666666");
        putRaw(statusTableName(target), Map.of("accountId", s(onlyTarget.toString()), "version", n(3),
                "accountStatus", s("ACTIVE"), "devAiAccess", s("NONE")));

        IdentityTransferRunner.PreloadCheck check = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());
        assertThat(check.report().clear()).isTrue();
        assertThat(check.report().copyRowsCompared()).isEqualTo(1L);
        assertThat(check.report().targetOnlyAccounts()).isEqualTo(1L);
        assertThat(check.toString()).doesNotContain(onlyTarget.toString());

        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult run = runner(new MemorySource(source), target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        // 사본 있는 BOB도 identity를 새로 쓰므로 WRITTEN이다. 세 계정 모두 쓰였다.
        assertThat(run.report().count(Outcome.WRITTEN)).isEqualTo(3L);

        IdentityTransferRunner.WholeRollbackReport rolled = runner(new MemorySource(source), target, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(run.report().runId()), check, new MemorySource(source), 2, true, true);

        assertThat(rolled.complete()).isTrue();
        assertThat(target.snapshot().values().stream().anyMatch(i -> i.table() == Table.ACCOUNT_STATUS
                && onlyTarget.toString().equals(i.pk()))).isTrue();
        assertThat(target.snapshot().values().stream().anyMatch(i -> i.table() == Table.ACCOUNT_STATUS
                && TransferTestFixtures.BOB.toString().equals(i.pk()))).isTrue();
    }
}
