package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.testkit.OutboxContractSuite;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.net.URI;
import java.util.List;
import java.util.UUID;

/**
 * DynamoDB Local(Testcontainers)에서 Outbox TCK를 돌린다. Docker가 없으면 컨테이너 기동에서 실패한다(건너뛰지 않는다).
 * 테스트마다 새 테이블을 만들어 서로의 임대·기록이 섞이지 않게 한다.
 */
@Tag("real-engine")
class DynamoOutboxContractIntegrationTest extends OutboxContractSuite {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final String DUE_INDEX = "outbox-due";
    private static DynamoDbClient client;

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    @Override
    protected Subject newSubject(OutboxPolicy policy) {
        String table = "outbox-it-" + UUID.randomUUID().toString().replace("-", "");
        client.createTable(CreateTableRequest.builder()
                .tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("gsi_pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("gsi_sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder()
                        .indexName(DUE_INDEX)
                        .keySchema(
                                KeySchemaElement.builder().attributeName("gsi_pk").keyType(KeyType.HASH).build(),
                                KeySchemaElement.builder().attributeName("gsi_sk").keyType(KeyType.RANGE).build())
                        .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
                        .build())
                .build());
        DynamoOutboxAdapter adapter = new DynamoOutboxAdapter(client, table, DUE_INDEX, 4, policy, new DynamoOutboxAdapter.OutboxObserver() {
            @Override public void itemSkipped(String key, RuntimeException cause) { }
            @Override public void quarantineFailed(String key, RuntimeException cause) { }
            @Override public void pageLimitReached(int pagesRead, int claimedSoFar) { }
            @Override public void claimStopped(RuntimeException cause, int claimedSoFar) { }
        });
        return new Subject() {
            @Override
            public OutboxRelayPort relay() {
                return adapter;
            }

            @Override
            public void appendInTransaction(List<OutboxEvent> events) {
                List<TransactWriteItem> items = new java.util.ArrayList<>();
                events.forEach(e -> adapter.stage(items, e));
                // 결과 해석: ConditionFailed면 중복이므로 전체 거부로 바꾼다.
                DynamoTransactions.Outcome outcome = new DynamoTransactions(client, 0)
                        .execute(items, UUID.randomUUID().toString());
                if (outcome instanceof DynamoTransactions.ConditionFailed) {
                    throw new com.ranikunlabs.platform.foundation.outbox.OutboxConflictException(
                            "eventId already present in transaction");
                }
                if (!(outcome instanceof DynamoTransactions.Committed)) {
                    throw new IllegalStateException("unexpected outcome " + outcome);
                }
            }

            @Override
            public AppendOutcome appendIdempotent(OutboxEvent event) {
                return adapter.appendIdempotent(event);
            }
        };
    }
}
