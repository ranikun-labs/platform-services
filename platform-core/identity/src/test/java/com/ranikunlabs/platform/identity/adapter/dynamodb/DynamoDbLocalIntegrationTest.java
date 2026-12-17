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
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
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

        assertThat(store.grantDevAi(account, 1, 2, GrantMode.AUTOMATIC)).isEqualTo(WriteResult.COMMITTED);
        AccountStatusMirror granted = store.read(account).orElseThrow();
        assertThat(granted.devAiAccess()).isEqualTo("GRANTED");

        assertThat(store.revokeDevAi(account, granted, 3, 0)).isEqualTo(WriteResult.COMMITTED);

        store.markRevokePending(account);
        // 회수 표식이 미완료면 부여는 PENDING_OPEN(부여 Transact의 인덱스 1 실패)으로 막힌다.
        assertThat(store.grantDevAi(account, 3, 4, GrantMode.OPERATOR_REGRANT)).isEqualTo(WriteResult.PENDING_OPEN);

        // 같은 버전으로만 닫힌다. 옛 버전의 종결 시도는 열린 채로 둔다.
        assertThat(store.resolveRevokePending(account, 2)).isEqualTo(ResolveOutcome.KEPT_OPEN);
        assertThat(store.resolveRevokePending(account, 3)).isEqualTo(ResolveOutcome.RESOLVED);
        assertThat(store.grantDevAi(account, 3, 4, GrantMode.OPERATOR_REGRANT)).isEqualTo(WriteResult.COMMITTED);
    }

    @Test
    void cancellationReasonsUseTheCodesTheAdapterAssumes() {
        // 첫 항목은 통과하고 둘째 항목만 실패하는 트랜잭션을 실제 엔진에 보낸다.
        TransactWriteItem passes = DynamoTransactions.check(IDENTITY,
                Map.of("pk", s("CHECK#" + UUID.randomUUID()), "sk", s("TOKEN")),
                "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of());
        TransactWriteItem fails = DynamoTransactions.check(STATUS,
                Map.of("accountId", s(UUID.randomUUID().toString())),
                "attribute_exists(#pk)", Map.of("#pk", "accountId"), Map.of());

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(passes, fails)
                    .clientRequestToken(UUID.randomUUID().toString())
                    .build());
            throw new AssertionError("expected the transaction to be cancelled");
        } catch (TransactionCanceledException canceled) {
            List<String> codes = canceled.cancellationReasons().stream().map(CancellationReason::code).toList();
            // 인메모리 시험 가정: 통과 항목은 "None", 실패 항목은 "ConditionalCheckFailed".
            assertThat(codes).containsExactly("None", "ConditionalCheckFailed");
        }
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

        OpenResult opened = refresh.open(account, RefreshMaterial.fromRawToken(r1));
        assertThat(opened).isInstanceOf(OpenResult.Opened.class);
        String familyId = ((OpenResult.Opened) opened).familyId();

        assertThat(refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(r2)))
                .isInstanceOf(RotationResult.Rotated.class);
        assertThat(refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(r3)))
                .isEqualTo(new RotationResult.Reused(familyId));
        // 승자 토큰도 family 폐기로 거부된다.
        assertThat(refresh.rotate(RefreshMaterial.fromRawToken(r2), RefreshMaterial.fromRawToken(raw())))
                .isInstanceOf(RotationResult.Invalid.class);

        List<Map<String, AttributeValue>> audits = auditItems(account);
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0).get("action").s()).isEqualTo("REUSE");
        assertThat(audits.get(0).get("familyId").s()).isEqualTo(familyId);
    }

    @Test
    void concurrentRotationsOfOneTokenYieldAtMostOneSuccess() throws Exception {
        DynamoRefreshTokenAdapter refresh = refreshAdapter();
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1);
        String r1 = raw();
        assertThat(refresh.open(account, RefreshMaterial.fromRawToken(r1))).isInstanceOf(OpenResult.Opened.class);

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
            long rotated = 0;
            for (Future<RotationResult> future : futures) {
                if (future.get() instanceof RotationResult.Rotated) {
                    rotated++;
                }
            }
            assertThat(rotated).isLessThanOrEqualTo(1);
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
        assertThat(refresh.open(account, RefreshMaterial.fromRawToken(r1))).isInstanceOf(OpenResult.Opened.class);

        // 마커를 family 생성 시각보다 미래로 둔다. 기존 family와 새 family 모두 거부돼야 한다.
        long future = System.currentTimeMillis() / 1000 + 3600;
        client.updateItem(UpdateItemRequest.builder()
                .tableName(STATUS)
                .key(Map.of("accountId", s(account.toString())))
                .updateExpression("SET #ra = :ra")
                .expressionAttributeNames(Map.of("#ra", "revokedAfter"))
                .expressionAttributeValues(Map.of(":ra", n(future)))
                .build());

        assertThat(refresh.rotate(RefreshMaterial.fromRawToken(r1), RefreshMaterial.fromRawToken(raw())))
                .isInstanceOf(RotationResult.AccountDenied.class);
        assertThat(refresh.open(account, RefreshMaterial.fromRawToken(raw())))
                .isInstanceOf(OpenResult.AccountDenied.class);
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
