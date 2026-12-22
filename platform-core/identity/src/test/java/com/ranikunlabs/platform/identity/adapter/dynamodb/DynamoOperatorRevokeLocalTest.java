package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.Audit;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.GrantMode;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.ServerSocket;
import java.net.URI;
import java.util.HashMap;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 운영자 회수 경로를 실제 DynamoDB 엔진(DynamoDB Local 인메모리, 내장 서버)에 대고 시험한다. Docker는 필요 없다.
 * 조건식 의미, 단일 Transact의 감사 기록 동반, 재실행 멱등, 옛 version 조건 실패, 표식 종결을 본다.
 */
class DynamoOperatorRevokeLocalTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 10;
    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/ops/session-1";
    private static final String REASON = "승인 티켓 기준 회수";
    private static final String STATUS = "account-status";
    private static final String IDENTITY = "identity";

    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;
    private static DynamoAccountStatusStoreAdapter store;
    private static AccountStatusCommandService service;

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
        client.createTable(CreateTableRequest.builder()
                .tableName(STATUS)
                .attributeDefinitions(AttributeDefinition.builder().attributeName("accountId")
                        .attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder().attributeName("accountId").keyType(KeyType.HASH).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build());
        client.createTable(CreateTableRequest.builder()
                .tableName(IDENTITY)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build());
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        store = new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, clock);
        service = new AccountStatusCommandService(store, clock, SKEW);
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

    @Test
    void operatorRevokeCommitsOnceThenRerunIsAlreadyRevokedWithoutAnotherAudit() {
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1, null);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        AccountStatusMirror after = store.read(account).orElseThrow();
        assertThat(after.devAiAccess()).isEqualTo("REVOKED");
        assertThat(after.version()).isEqualTo(2);
        assertThat(after.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(auditCount(account)).isEqualTo(1);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.read(account).orElseThrow().version()).isEqualTo(2);
        assertThat(auditCount(account)).isEqualTo(1);
    }

    @Test
    void staleVersionConditionFailsAndWritesNeitherRevokeNorAudit() {
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 3, null);
        // 옛 version(2)으로 쓴 회수는 조건에서 막힌다. 계정 항목과 감사 항목 모두 쓰지 않는다.
        WriteResult stale = store.revokeDevAiByOperator(account,
                new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null, "GRANTED"), 3, NOW,
                new Audit("DEV_AI_REVOKE", Instant.ofEpochSecond(NOW), OPERATOR, REASON));

        assertThat(stale).isEqualTo(WriteResult.CONDITION_FAILED);
        AccountStatusMirror row = store.read(account).orElseThrow();
        assertThat(row.devAiAccess()).isEqualTo("GRANTED");
        assertThat(row.version()).isEqualTo(3);
        assertThat(auditCount(account)).isZero();
    }

    @Test
    void neverGrantedAccountIsNotGrantedAndNothingIsWritten() {
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", null, 1, null);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.NOT_GRANTED);
        AccountStatusMirror row = store.read(account).orElseThrow();
        assertThat(row.devAiAccess()).isNull();
        assertThat(row.version()).isEqualTo(1);
        assertThat(auditCount(account)).isZero();
    }

    @Test
    void emptyDevAiAccountIsRevokedWithOneAuditAndItsOpenMarkIsClosed() {
        UUID account = UUID.randomUUID();
        putAccount(account, "INACTIVE", null, 1, null);
        client.putItem(PutItemRequest.builder().tableName(IDENTITY)
                .item(Map.of("pk", s("ACCT#" + account), "sk", s("PROFILE"))).build());
        store.markRevokePending(account);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        AccountStatusMirror row = store.read(account).orElseThrow();
        assertThat(row.status()).isEqualTo(AccountStatus.INACTIVE);
        assertThat(row.devAiAccess()).isEqualTo("REVOKED");
        assertThat(row.version()).isEqualTo(2);
        assertThat(row.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(auditCount(account)).isEqualTo(1);
        assertThat(new DynamoRevokePendingAdapter(client, IDENTITY).isOpen(account)).isFalse();

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(auditCount(account)).isEqualTo(1);
    }

    @Test
    void rerunClosesAnOpenPendingMarkSoRegrantIsNotBlockedByIt() {
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "REVOKED", 2, NOW);
        store.markRevokePending(account);
        // 미완료 표식이 열려 있으면 재부여는 PENDING_OPEN으로 막힌다.
        assertThat(store.grantDevAi(account, 2, 3, GrantMode.OPERATOR_REGRANT)).isEqualTo(WriteResult.PENDING_OPEN);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.grantDevAi(account, 2, 3, GrantMode.OPERATOR_REGRANT)).isEqualTo(WriteResult.COMMITTED);
        assertThat(auditCount(account)).isZero();
    }

    @Test
    void revokedAccountCanBeRegrantedByTheOperatorGrantPathOnTheRealEngine() {
        UUID account = UUID.randomUUID();
        putAccount(account, "ACTIVE", "GRANTED", 1, null);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        // 회수 뒤 version은 2다. 운영자 재부여는 REVOKED일 때만 쓰고, 표식이 없으므로 COMMITTED다.
        assertThat(store.grantDevAi(account, 2, 3, GrantMode.OPERATOR_REGRANT)).isEqualTo(WriteResult.COMMITTED);
        assertThat(store.read(account).orElseThrow().devAiAccess()).isEqualTo("GRANTED");
    }

    private static void putAccount(UUID account, String status, String devAi, long version, Long mcpRevokedAfter) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("accountId", s(account.toString()));
        item.put("accountStatus", s(status));
        item.put("version", n(version));
        if (mcpRevokedAfter != null) {
            item.put("mcpRevokedAfter", n(mcpRevokedAfter));
        }
        if (devAi != null) {
            item.put("devAiAccess", s(devAi));
        }
        client.putItem(PutItemRequest.builder().tableName(STATUS).item(item).build());
    }

    private static int auditCount(UUID account) {
        return client.query(QueryRequest.builder()
                        .tableName(IDENTITY)
                        .keyConditionExpression("pk = :pk AND begins_with(sk, :audit)")
                        .expressionAttributeValues(Map.of(
                                ":pk", s("ACCT#" + account),
                                ":audit", s("AUDIT#")))
                        .build())
                .count();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
