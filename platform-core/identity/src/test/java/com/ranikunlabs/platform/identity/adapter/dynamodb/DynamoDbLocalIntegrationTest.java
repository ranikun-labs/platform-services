package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.GrantMode;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.ResolveOutcome;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.OpenResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.RotationResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 DynamoDB 엔진(DynamoDB Local, Testcontainers)에 대한 통합 시험.
 *
 * <p>메모리 대체({@link InMemoryDynamoDb})가 가정한 조건식 의미와 CancellationReasons 코드 형식을 실제 엔진으로 확인한다.
 * 자격증명은 DynamoDB Local용 더미 값이고 엔드포인트는 컨테이너 주소로만 간다. 실제 AWS에는 연결하지 않는다.
 * Docker가 없으면 다른 Testcontainers 시험과 같이 컨테이너 시작에서 실패한다.
 */
class DynamoDbLocalIntegrationTest {

    /** 버전 고정. 다이제스트 고정은 이 환경에서 확인하지 못했다(NOT_RUN 항목). */
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final String IDENTITY = "identity-it-" + UUID.randomUUID().toString().replace("-", "");
    private static final String STATUS = "account-status-it-" + UUID.randomUUID().toString().replace("-", "");
    private static DynamoDbClient client;

    @BeforeAll
    static void createTables() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        createTable(IDENTITY, "pk", "sk");
        createTable(STATUS, "accountId", null);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    // ---- (A) 계정 상태 Transact와 회수 표식 -------------------------------------------------

    @Test
    void grantRevokeAndPendingMarkerUseRealConditionsAndReasons() {
        DynamoAccountStatusStoreAdapter store = new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, Clock.systemUTC());
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", null, 1);

        WriteResult first = call("grantDevAi(AUTOMATIC) first", () -> store.grantDevAi(account, 1, 2, GrantMode.AUTOMATIC));
        assertThat(first).as("first grant=%s", first).isEqualTo(WriteResult.COMMITTED);
        AccountStatusMirror granted = store.read(account).orElseThrow();
        assertThat(granted.devAiAccess()).isEqualTo("GRANTED");

        WriteResult revoked = call("revokeDevAi", () -> store.revokeDevAi(account, granted, 3, 0));
        assertThat(revoked).as("revoke=%s", revoked).isEqualTo(WriteResult.COMMITTED);

        call("markRevokePending", () -> {
            store.markRevokePending(account);
            return null;
        });
        // 회수 표식이 미완료면 부여는 PENDING_OPEN(부여 Transact의 인덱스 1 실패)으로 막힌다.
        WriteResult blocked = call("grantDevAi(OPERATOR_REGRANT) while pending",
                () -> store.grantDevAi(account, 3, 4, GrantMode.OPERATOR_REGRANT));
        assertThat(blocked).as("grant while pending=%s", blocked).isEqualTo(WriteResult.PENDING_OPEN);

        // 같은 버전으로만 닫힌다. 옛 버전의 종결 시도는 열린 채로 둔다.
        ResolveOutcome stale = call("resolveRevokePending(stale)", () -> store.resolveRevokePending(account, 2));
        assertThat(stale).as("stale resolve=%s", stale).isEqualTo(ResolveOutcome.KEPT_OPEN);
        ResolveOutcome current = call("resolveRevokePending(current)", () -> store.resolveRevokePending(account, 3));
        assertThat(current).as("current resolve=%s", current).isEqualTo(ResolveOutcome.RESOLVED);
        WriteResult regranted = call("grantDevAi(OPERATOR_REGRANT) after resolve",
                () -> store.grantDevAi(account, 3, 4, GrantMode.OPERATOR_REGRANT));
        assertThat(regranted).as("regrant=%s", regranted).isEqualTo(WriteResult.COMMITTED);
    }

    @Test
    void cancellationReasonsUseTheCodesTheAdapterAssumes() {
        // null 값 맵을 써서 빈 ExpressionAttributeValues 문제와 분리한다. 이 시험은 취소 사유 코드 형식만 본다.
        TransactWriteItem passes = DynamoTransactions.check(IDENTITY,
                Map.of("pk", s("CHECK#" + UUID.randomUUID()), "sk", s("TOKEN")),
                "attribute_not_exists(#pk)", Map.of("#pk", "pk"), null);
        TransactWriteItem fails = DynamoTransactions.check(STATUS,
                Map.of("accountId", s(UUID.randomUUID().toString())),
                "attribute_exists(#pk)", Map.of("#pk", "accountId"), null);

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(passes, fails)
                    .clientRequestToken(UUID.randomUUID().toString())
                    .build());
            throw new AssertionError("expected the transaction to be cancelled, but it committed");
        } catch (TransactionCanceledException canceled) {
            List<String> codes = canceled.cancellationReasons().stream().map(CancellationReason::code).toList();
            // 인메모리 시험 가정: 통과 항목은 "None", 실패 항목은 "ConditionalCheckFailed".
            assertThat(codes).as("reasons=%s", awsDescription(canceled)).containsExactly("None", "ConditionalCheckFailed");
        }
    }

    /**
     * 엔진 제약 회귀 감시. 빈 ExpressionAttributeValues를 요청에 실으면 실제 엔진이 거부하고, 필드를 생략하면 통과한다.
     * DynamoTransactions 헬퍼는 빈 맵을 생략하므로 여기서는 헬퍼를 거치지 않고 SDK 요청을 직접 만든다.
     */
    @Test
    void emptyExpressionAttributeValuesIsRejectedByTheEngineAndOmissionPasses() {
        String emptyMap = probe(rawCheck(true));
        String omitted = probe(rawCheck(false));
        assertThat(omitted).as("omitted values=%s; empty values=%s", omitted, emptyMap).isEqualTo("OK");
        assertThat(emptyMap).as("omitted values=%s; empty values=%s", omitted, emptyMap).contains("ValidationException");
    }

    /** 키만 다른 ConditionCheck 한 항목. sendValuesMap이면 빈 ExpressionAttributeValues를 실어 보낸다. */
    private static TransactWriteItem rawCheck(boolean sendValuesMap) {
        ConditionCheck.Builder check = ConditionCheck.builder()
                .tableName(IDENTITY)
                .key(Map.of("pk", s("PROBE#" + UUID.randomUUID()), "sk", s("TOKEN")))
                .conditionExpression("attribute_not_exists(#pk)")
                .expressionAttributeNames(Map.of("#pk", "pk"));
        if (sendValuesMap) {
            check.expressionAttributeValues(Map.of());
        }
        return TransactWriteItem.builder().conditionCheck(check.build()).build();
    }

    // ---- (B) refresh family ------------------------------------------------------------

    @Test
    void openRotateReuseRevokesFamilyAndWritesOneAuditItem() {
        DynamoRefreshTokenAdapter refresh = refreshAdapter();
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1);
        String r1 = raw();
        String r2 = raw();
        String r3 = raw();

        OpenResult opened = call("open", () -> refresh.open(account, RefreshMaterial.fromRawToken(r1)));
        assertThat(opened).as("open=%s", opened).isInstanceOf(OpenResult.Opened.class);
        String familyId = ((OpenResult.Opened) opened).familyId();

        RotationResult first = call("rotate#1", () -> refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(r2)));
        assertThat(first).as("first rotate=%s", first).isInstanceOf(RotationResult.Rotated.class);
        RotationResult reuse = call("rotate#2", () -> refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(r3)));
        assertThat(reuse).as("reuse rotate=%s", reuse).isEqualTo(new RotationResult.Reused(familyId));
        // 승자 토큰도 family 폐기로 거부된다.
        RotationResult afterRevoke = call("rotate#3", () -> refresh.rotate(RefreshMaterial.fromRawToken(r2), RefreshMaterial.fromRawToken(raw())));
        assertThat(afterRevoke).as("after revoke=%s", afterRevoke).isInstanceOf(RotationResult.Invalid.class);

        List<Map<String, AttributeValue>> audits = auditItems(account);
        assertThat(audits).as("audit items=%d", audits.size()).hasSize(1);
        assertThat(audits.get(0).get("action").s()).isEqualTo("REUSE");
        assertThat(audits.get(0).get("familyId").s()).isEqualTo(familyId);
    }

    @Test
    void concurrentRotationsOfOneTokenYieldAtMostOneSuccess() throws Exception {
        DynamoRefreshTokenAdapter refresh = refreshAdapter();
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1);
        String r1 = raw();
        OpenResult opened = call("open", () -> refresh.open(account, RefreshMaterial.fromRawToken(r1)));
        assertThat(opened).as("open=%s", opened).isInstanceOf(OpenResult.Opened.class);

        int contenders = 20;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<RotationResult>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                RefreshMaterial next = RefreshMaterial.fromRawToken(raw());
                futures.add(pool.submit(() -> {
                    start.await();
                    return refresh.rotate(RefreshMaterial.fromRawToken(r1), next);
                }));
            }
            start.countDown();
            List<RotationResult> results = new ArrayList<>();
            for (Future<RotationResult> future : futures) {
                results.add(future.get());
            }
            long rotated = results.stream().filter(r -> r instanceof RotationResult.Rotated).count();
            assertThat(rotated).as("results=%s", results).isLessThanOrEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void revocationMarkerDeniesRotationAndOpen() {
        DynamoRefreshTokenAdapter refresh = refreshAdapter();
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1);
        String r1 = raw();
        OpenResult opened = call("open", () -> refresh.open(account, RefreshMaterial.fromRawToken(r1)));
        assertThat(opened).as("open=%s", opened).isInstanceOf(OpenResult.Opened.class);

        // 마커를 family 생성 시각보다 미래로 둔다. 기존 family와 새 family 모두 거부돼야 한다.
        long future = System.currentTimeMillis() / 1000 + 3600;
        call("set revokedAfter", () -> client.updateItem(UpdateItemRequest.builder()
                .tableName(STATUS)
                .key(Map.of("accountId", s(account.toString())))
                .updateExpression("SET #ra = :ra")
                .expressionAttributeNames(Map.of("#ra", "revokedAfter"))
                .expressionAttributeValues(Map.of(":ra", n(future)))
                .build()));

        RotationResult rotated = call("rotate after marker", () -> refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(raw())));
        assertThat(rotated).as("rotate after marker=%s", rotated).isInstanceOf(RotationResult.AccountDenied.class);
        OpenResult reopened = call("open after marker", () -> refresh.open(account, RefreshMaterial.fromRawToken(raw())));
        assertThat(reopened).as("open after marker=%s", reopened).isInstanceOf(OpenResult.AccountDenied.class);
    }

    // ---- 진단 도우미 --------------------------------------------------------------------

    /** 원인 체인에서 AWS 오류 코드·메시지와 (있으면) 취소 사유를 한 줄로 만든다. */
    static String awsDescription(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AwsServiceException aws) {
                String code = aws.awsErrorDetails() == null ? "none" : aws.awsErrorDetails().errorCode();
                String message = aws.awsErrorDetails() == null ? aws.getMessage() : aws.awsErrorDetails().errorMessage();
                String reasons = "";
                if (cause instanceof TransactionCanceledException canceled && canceled.cancellationReasons() != null) {
                    reasons = " reasons=" + canceled.cancellationReasons().stream()
                            .map(r -> r.code() + "/" + r.message()).toList();
                }
                return cause.getClass().getSimpleName() + " code=" + code + " message=" + message + reasons;
            }
        }
        return failure.getClass().getSimpleName() + ": " + failure.getMessage();
    }

    /** 실패를 원인과 함께 AssertionError로 올린다. 어댑터가 감싼 SDK 예외도 드러난다. */
    private static <T> T call(String label, Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException failure) {
            throw new AssertionError(label + " threw " + awsDescription(failure), failure);
        }
    }

    /** 한 항목 트랜잭션을 보내고 결과를 문자열로 돌려준다. */
    private static String probe(TransactWriteItem item) {
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(item)
                    .clientRequestToken(UUID.randomUUID().toString())
                    .build());
            return "OK";
        } catch (RuntimeException failure) {
            return awsDescription(failure);
        }
    }

    // ---- 도우미 ------------------------------------------------------------------------

    private static DynamoRefreshTokenAdapter refreshAdapter() {
        return new DynamoRefreshTokenAdapter(client, IDENTITY, STATUS, Clock.systemUTC(), 40);
    }

    private static void createTable(String name, String hashKey, String rangeKey) {
        CreateTableRequest.Builder builder = CreateTableRequest.builder()
                .tableName(name)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(AttributeDefinition.builder()
                        .attributeName(hashKey).attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder().attributeName(hashKey).keyType(KeyType.HASH).build());
        if (rangeKey != null) {
            builder.attributeDefinitions(
                    AttributeDefinition.builder().attributeName(hashKey).attributeType(ScalarAttributeType.S).build(),
                    AttributeDefinition.builder().attributeName(rangeKey).attributeType(ScalarAttributeType.S).build());
            builder.keySchema(
                    KeySchemaElement.builder().attributeName(hashKey).keyType(KeyType.HASH).build(),
                    KeySchemaElement.builder().attributeName(rangeKey).keyType(KeyType.RANGE).build());
        }
        client.createTable(builder.build());
    }

    private static void putAccount(UUID account, String status, String devAi, long version) {
        Map<String, AttributeValue> item = new java.util.HashMap<>();
        item.put("accountId", s(account.toString()));
        item.put("accountStatus", s(status));
        item.put("version", n(version));
        if (devAi != null) {
            item.put("devAiAccess", s(devAi));
        }
        client.putItem(PutItemRequest.builder().tableName(STATUS).item(item).build());
    }

    private static List<Map<String, AttributeValue>> auditItems(UUID account) {
        return client.query(QueryRequest.builder()
                        .tableName(IDENTITY)
                        .consistentRead(true)
                        .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                        .expressionAttributeNames(Map.of("#pk", "pk", "#sk", "sk"))
                        .expressionAttributeValues(Map.of(":pk", s("ACCT#" + account), ":prefix", s("AUDIT#")))
                        .build())
                .items();
    }

    private static String raw() {
        return SecureTokenGenerator.urlToken();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
