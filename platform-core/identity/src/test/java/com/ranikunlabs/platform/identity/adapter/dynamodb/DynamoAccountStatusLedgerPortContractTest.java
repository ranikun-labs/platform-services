package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.contract.AccountStatusLedgerPortContractTest;
import com.ranikunlabs.platform.identity.core.AccountStatus;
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
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DynamoDB 원장({@link DynamoAccountStatusLedgerAdapter}) 공용 계약 시험. DynamoDB Local(Testcontainers)을 쓴다.
 * 실제 AWS에는 연결하지 않는다. Docker가 없으면 컨테이너 시작에서 실패한다.
 *
 * <p>DynamoDB 전용 차이는 아래 이름 붙은 시험으로 고정한다. 전이(recordTransition)와 REVOKED 기록은 지원하지 않아
 * 예외가 나고 아무것도 쓰지 않는다.
 */
class DynamoAccountStatusLedgerPortContractTest extends AccountStatusLedgerPortContractTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final String IDENTITY = "identity-ledger-it-" + UUID.randomUUID().toString().replace("-", "");
    private static final String STATUS = "account-status-ledger-it-" + UUID.randomUUID().toString().replace("-", "");
    private static DynamoDbClient client;

    @BeforeAll
    static void createTables() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        createTable(STATUS, "accountId", null);
        createTable(IDENTITY, "pk", "sk");
    }

    @AfterAll
    static void stopDynamo() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    @Override
    protected AccountStatusLedgerPort createPort() {
        Clock clock = Clock.systemUTC();
        return new DynamoAccountStatusLedgerAdapter(
                new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, clock), clock);
    }

    @Override
    protected void seedAccount(UUID accountId, AccountStatus status, long version, String devAiAccessOrNull) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("accountId", AttributeValue.builder().s(accountId.toString()).build());
        item.put("accountStatus", AttributeValue.builder().s(status.name()).build());
        item.put("version", AttributeValue.builder().n(Long.toString(version)).build());
        if (devAiAccessOrNull != null) {
            item.put("devAiAccess", AttributeValue.builder().s(devAiAccessOrNull).build());
        }
        client.putItem(PutItemRequest.builder().tableName(STATUS).item(item).build());
    }

    @Override
    protected Snapshot readBack(UUID accountId) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder()
                .tableName(STATUS)
                .key(Map.of("accountId", AttributeValue.builder().s(accountId.toString()).build()))
                .consistentRead(true)
                .build()).item();
        if (item == null || item.isEmpty()) {
            return null;
        }
        AttributeValue access = item.get("devAiAccess");
        return new Snapshot(
                AccountStatus.valueOf(item.get("accountStatus").s()),
                Long.parseLong(item.get("version").n()),
                access == null ? null : access.s());
    }

    /** DynamoDB 전용: 전이는 지원하지 않는다. 예외가 나고 계정 행은 그대로다. */
    @Test
    void recordTransitionIsUnsupportedAndWritesNothing() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 6L, null);
        AccountStatusLedgerPort ledger = createPort();

        assertThatThrownBy(() -> ledger.withLockedAccount(account, view -> {
            view.recordTransition(AccountStatus.INACTIVE, view.version() + 1);
            return null;
        })).isInstanceOf(UnsupportedOperationException.class);

        assertThat(readBack(account)).isEqualTo(new Snapshot(AccountStatus.ACTIVE, 6L, null));
    }

    /** DynamoDB 전용: REVOKED 기록은 지원하지 않는다. 예외가 나고 계정 행은 그대로다. */
    @Test
    void recordDevAiRevokedIsUnsupportedAndWritesNothing() throws Exception {
        UUID account = UUID.randomUUID();
        seedAccount(account, AccountStatus.ACTIVE, 8L, "GRANTED");
        AccountStatusLedgerPort ledger = createPort();

        assertThatThrownBy(() -> ledger.withLockedAccount(account, view -> {
            view.recordDevAiAccess("REVOKED", view.version() + 1);
            return null;
        })).isInstanceOf(UnsupportedOperationException.class);

        assertThat(readBack(account)).isEqualTo(new Snapshot(AccountStatus.ACTIVE, 8L, "GRANTED"));
    }

    private static void createTable(String name, String hashKey, String rangeKey) {
        var definitions = new java.util.ArrayList<AttributeDefinition>();
        definitions.add(AttributeDefinition.builder().attributeName(hashKey).attributeType(ScalarAttributeType.S).build());
        var keys = new java.util.ArrayList<KeySchemaElement>();
        keys.add(KeySchemaElement.builder().attributeName(hashKey).keyType(KeyType.HASH).build());
        if (rangeKey != null) {
            definitions.add(AttributeDefinition.builder().attributeName(rangeKey).attributeType(ScalarAttributeType.S).build());
            keys.add(KeySchemaElement.builder().attributeName(rangeKey).keyType(KeyType.RANGE).build());
        }
        client.createTable(CreateTableRequest.builder()
                .tableName(name)
                .attributeDefinitions(definitions)
                .keySchema(keys)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build());
    }
}
