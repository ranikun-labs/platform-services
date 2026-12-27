package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * 저장소 시험이 함께 쓰는 실제 DynamoDB 엔진(DynamoDB Local 2.5.2)의 표. 자격증명은 더미 값이고 컨테이너에만 연결한다.
 * Docker가 없으면 건너뛰지 않고 실패한다. 컨테이너는 시험 JVM이 끝나면 Testcontainers가 지운다.
 */
final class LocalDocumentHubTable {

    static final String NAME = "document-hub-store-it";
    static final DynamoDbClient CLIENT;

    static {
        var container = new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2"))
                .withExposedPorts(8000);
        container.start();
        CLIENT = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + container.getHost() + ":" + container.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        CLIENT.createTable(request -> request.tableName(NAME).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
    }

    private LocalDocumentHubTable() {
    }

    /** 실제 호출 앞뒤에 다른 일을 끼워 넣는다. */
    interface Around {
        Object call(String operation, Object request, Callable<Object> engine) throws Exception;
    }

    static DynamoDbClient around(Around around) {
        return (DynamoDbClient) Proxy.newProxyInstance(LocalDocumentHubTable.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, arguments) -> {
                    if (method.isDefault() && arguments[0] instanceof java.util.function.Consumer<?>) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, arguments);
                    }
                    return around.call(method.getName(), arguments[0], () -> {
                        try {
                            return method.invoke(CLIENT, arguments);
                        } catch (InvocationTargetException failure) {
                            throw (Exception) failure.getCause();
                        }
                    });
                });
    }

    static void put(Map<String, AttributeValue> item) {
        CLIENT.putItem(request -> request.tableName(NAME).item(item));
    }

    static void remove(Map<String, AttributeValue> key) {
        CLIENT.deleteItem(request -> request.tableName(NAME).key(key));
    }

    static Map<String, AttributeValue> get(Map<String, AttributeValue> key) {
        return CLIENT.getItem(request -> request.tableName(NAME).key(key).consistentRead(true)).item();
    }

    static void set(Map<String, AttributeValue> key, String attribute, AttributeValue value) {
        Map<String, AttributeValue> item = new HashMap<>(get(key));
        item.put(attribute, value);
        put(item);
    }

    /** 계정 삭제 절차의 닫기. 저장한 적이 없는 계정에도 닫힌 항목을 남긴다. */
    static void close(AccountId account) {
        if (get(DocumentHubItems.usageKey(account)).isEmpty()) {
            put(DocumentHubItems.usage(account, StorageUsage.EMPTY));
        }
        set(DocumentHubItems.usageKey(account), "status", AttributeValue.fromS("CLOSED"));
    }

    /** 계정의 모든 항목. 시험 계정은 1MB를 넘지 않는다. */
    static List<Map<String, AttributeValue>> items(AccountId account) {
        return CLIENT.query(request -> request.tableName(NAME).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", DocumentHubItems.partition(account)))
                .consistentRead(true)).items();
    }
}
