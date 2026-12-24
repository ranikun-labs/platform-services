package com.ranikunlabs.platform.foundation.dynamo;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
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
import software.amazon.awssdk.services.dynamodb.model.IdempotentParameterMismatchException;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 같은 ClientRequestToken 재전송의 멱등성을 DynamoDB Local에서 확인한다(RPL-597).
 *
 * <p>확인하는 것(AWS 문서 기준): 같은 토큰과 같은 요청을 다시 보내면 한 번만 반영된다. 같은 토큰에 내용이 다른 요청을
 * 보내면 {@code IdempotentParameterMismatch}로 거부되고 아무것도 반영되지 않는다. 반영 여부는 카운터 한 개로 본다.
 *
 * <p>DynamoDB Local이 이 규칙을 실제 엔진과 다르게 구현하면 이 시험이 실패한다. 실패를 건너뛰거나 기대값을 낮추지 않는다.
 * 실패하면 그 사실을 NOT_RUN이 아니라 실제 차이로 보고한다. 이 시험은 Docker가 있는 환경(CI)에서만 돈다.
 */
@Tag("real-engine")
class DynamoDbLocalRequestTokenReplayIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final String TABLE = "foundation-token-it-" + UUID.randomUUID().toString().replace("-", "");
    private static DynamoDbClient client;

    @BeforeAll
    static void createTable() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .build());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    /** 카운터를 amount만큼 올리는 한 항목 트랜잭션. 같은 요청이 두 번 반영되면 값이 2가 된다. */
    private static List<TransactWriteItem> addToCounter(String id, long amount) {
        return List.of(TransactWriteItem.builder().update(Update.builder()
                .tableName(TABLE)
                .key(Map.of("pk", s(id), "sk", s("COUNTER")))
                .updateExpression("ADD #n :amount")
                .expressionAttributeNames(Map.of("#n", "n"))
                .expressionAttributeValues(Map.of(":amount", AttributeValue.builder().n(Long.toString(amount)).build()))
                .build()).build());
    }

    private long counter(String id) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder()
                .tableName(TABLE)
                .key(Map.of("pk", s(id), "sk", s("COUNTER")))
                .consistentRead(true)
                .build()).item();
        return item.isEmpty() ? 0L : Long.parseLong(item.get("n").n());
    }

    @Test
    void sameTokenAndSameRequestReplayedTwiceAppliesOnce() {
        String id = "REPLAY-" + UUID.randomUUID();
        String token = UUID.randomUUID().toString();
        DynamoTransactions tx = new DynamoTransactions(client, 0);

        DynamoTransactions.Outcome first = tx.execute(addToCounter(id, 1), token);
        DynamoTransactions.Outcome replay = tx.execute(addToCounter(id, 1), token);

        assertThat(first).isInstanceOf(DynamoTransactions.Committed.class);
        assertThat(replay).isInstanceOf(DynamoTransactions.Committed.class);
        assertThat(counter(id)).isEqualTo(1L);
    }

    @Test
    void sameTokenWithDifferentContentIsRefusedAndWritesNothing() {
        String id = "MISMATCH-" + UUID.randomUUID();
        String token = UUID.randomUUID().toString();
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        assertThat(tx.execute(addToCounter(id, 1), token)).isInstanceOf(DynamoTransactions.Committed.class);

        // 같은 토큰, 다른 내용(증가량 5). AWS는 IdempotentParameterMismatch로 거부한다.
        assertThatThrownBy(() -> tx.execute(addToCounter(id, 5), token))
                .isInstanceOf(TransactionStoreException.class)
                .hasCauseInstanceOf(IdempotentParameterMismatchException.class);

        assertThat(counter(id)).isEqualTo(1L);
    }
}
