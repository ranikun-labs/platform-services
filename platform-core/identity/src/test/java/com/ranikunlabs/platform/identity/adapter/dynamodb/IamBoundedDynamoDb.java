package com.ranikunlabs.platform.identity.adapter.dynamodb;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * 시험용 권한 경계. 계약 §17.3이 Identity Lambda에 준 네 동작(GetItem·PutItem·UpdateItem·ConditionCheckItem)만 통과시키고
 * 나머지는 실제 IAM처럼 AccessDenied로 거부한다. TransactWriteItems는 담긴 항목의 동작으로 판정한다.
 */
final class IamBoundedDynamoDb {

    static final String GET = "GetItem";
    static final String PUT = "PutItem";
    static final String UPDATE = "UpdateItem";
    static final String CHECK = "ConditionCheckItem";

    /** 클라이언트 메서드 이름 → IAM 동작. transactWriteItems는 항목별로 따로 본다. */
    private static final Map<String, String> SINGLE = Map.of("getItem", GET, "putItem", PUT, "updateItem", UPDATE);
    private static final Set<String> LOCAL = Set.of("close", "serviceName", "toString", "hashCode", "equals");

    private final Set<String> used = new ConcurrentSkipListSet<>();
    private final DynamoDbClient client;

    IamBoundedDynamoDb(DynamoDbClient target) {
        this.client = (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("transactWriteItems".equals(name) && args[0] instanceof TransactWriteItemsRequest request) {
                        request.transactItems().forEach(this::allowTransactItem);
                    } else if (SINGLE.containsKey(name)) {
                        used.add(SINGLE.get(name));
                    } else if (!LOCAL.contains(name)) {
                        throw denied(name);
                    }
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    DynamoDbClient client() {
        return client;
    }

    /** 실제로 쓰인 IAM 동작. */
    Set<String> used() {
        return Set.copyOf(used);
    }

    private void allowTransactItem(TransactWriteItem item) {
        if (item.delete() != null) {
            throw denied("DeleteItem");
        }
        if (item.put() != null) {
            used.add(PUT);
        }
        if (item.update() != null) {
            used.add(UPDATE);
        }
        if (item.conditionCheck() != null) {
            used.add(CHECK);
        }
    }

    private static DynamoDbException denied(String action) {
        return (DynamoDbException) DynamoDbException.builder().statusCode(400)
                .message("AccessDeniedException: not authorized to perform " + action).build();
    }
}
