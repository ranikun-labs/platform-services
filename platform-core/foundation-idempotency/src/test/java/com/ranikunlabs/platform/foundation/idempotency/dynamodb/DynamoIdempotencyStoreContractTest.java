package com.ranikunlabs.platform.foundation.idempotency.dynamodb;

import com.ranikunlabs.platform.foundation.idempotency.IdempotencyStore;
import com.ranikunlabs.platform.foundation.idempotency.testkit.IdempotencyContractSuite;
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
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.UUID;

/**
 * DynamoDB Local 2.5.2 실제 엔진(Testcontainers)으로 TCK를 돌린다. Docker가 없으면 컨테이너 시작에서 실패한다(건너뛰지 않는다).
 * 자격증명은 DynamoDB Local용 더미 값이고 엔드포인트는 컨테이너 주소만 쓴다. 실제 AWS에는 연결하지 않는다.
 */
@Tag("real-engine")
class DynamoIdempotencyStoreContractTest extends IdempotencyContractSuite {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final DynamoDbClient CLIENT = DynamoDbClient.builder()
            .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
            .region(Region.AP_NORTHEAST_2)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
            .build();

    @Override
    protected Subject newSubject() {
        // 테스트마다 새 테이블을 쓴다. 상태가 섞이지 않는다.
        String table = "idem-it-" + UUID.randomUUID().toString().replace("-", "");
        CLIENT.createTable(CreateTableRequest.builder()
                .tableName(table)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build());
        DynamoIdempotencyStore store = new DynamoIdempotencyStore(CLIENT, table);
        return new Subject() {
            @Override
            public IdempotencyStore store() {
                return store;
            }

            @Override
            public void seedResource(String resourceId) {
                store.seedResource(resourceId);
            }

            @Override
            public boolean resourceExists(String resourceId) {
                return store.resourceExists(resourceId);
            }

            @Override
            public long resourceCount() {
                return store.resourceCount();
            }
        };
    }
}
