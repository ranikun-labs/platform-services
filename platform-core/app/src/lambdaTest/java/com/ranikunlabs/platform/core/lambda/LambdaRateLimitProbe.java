package com.ranikunlabs.platform.core.lambda;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 테스트 전용 DynamoDB 대역. IP 제한 카운터의 UpdateItem만 흉내 낸다(실제 DynamoDB·Docker 불필요).
 * 조건식 {@code attribute_not_exists(count) OR count < :limit}을 그대로 따라 한도를 넘으면
 * {@link ConditionalCheckFailedException}을 던진다. 모든 시도의 파티션 키(RL#...)를 기록해 키가 IP마다 다른지 검증한다.
 * 값은 모두 테스트용 자리값이다.
 */
final class LambdaRateLimitProbe {

    private static final Map<String, Integer> COUNTS = new HashMap<>();
    private static final List<String> ATTEMPTED_KEYS = new ArrayList<>();
    private static final Map<String, Map<String, AttributeValue>> ACCOUNTS = new HashMap<>();

    private LambdaRateLimitProbe() {
    }

    static synchronized void reset() {
        COUNTS.clear();
        ATTEMPTED_KEYS.clear();
        ACCOUNTS.clear();
    }

    /** 지금까지 UpdateItem이 호출된 파티션 키 목록(허용·거부 모두). */
    static synchronized List<String> attemptedKeys() {
        return List.copyOf(ATTEMPTED_KEYS);
    }

    static synchronized void record(UpdateItemRequest request) {
        String pk = request.key().get("pk").s();
        ATTEMPTED_KEYS.add(pk);
        int limit = Integer.parseInt(request.expressionAttributeValues().get(":limit").n());
        int current = COUNTS.getOrDefault(pk, 0);
        if (current >= limit) {
            throw ConditionalCheckFailedException.builder().message("probe: over limit").build();
        }
        COUNTS.put(pk, current + 1);
    }

    /** 계정 상태 행 하나를 둔다. 문서 허브 본인 확인 시험용이다. */
    static synchronized void putAccount(Map<String, AttributeValue> item) {
        ACCOUNTS.put(item.get("accountId").s(), item);
    }

    /** 계정 상태 표만 답한다. 다른 표(회수 표식)는 빈 행이다. */
    private static synchronized Map<String, AttributeValue> account(GetItemRequest request) {
        AttributeValue id = request.key().get("accountId");
        return id == null ? Map.of() : ACCOUNTS.getOrDefault(id.s(), Map.of());
    }

    /** UpdateItem과 계정 상태 GetItem만 처리하는 DynamoDbClient 대역. 다른 호출은 명시적으로 실패시켜 숨은 의존을 드러낸다. */
    static DynamoDbClient fakeDynamoDbClient() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "updateItem" -> {
                            if (args != null && args.length == 1 && args[0] instanceof UpdateItemRequest request) {
                                record(request);
                                return null;
                            }
                            throw new UnsupportedOperationException("probe: only the UpdateItemRequest form is faked");
                        }
                        case "getItem" -> {
                            return GetItemResponse.builder().item(account((GetItemRequest) args[0])).build();
                        }
                        case "serviceName" -> {
                            return "dynamodb";
                        }
                        case "close" -> {
                            return null;
                        }
                        case "toString" -> {
                            return "LambdaRateLimitProbe.fakeDynamoDbClient";
                        }
                        case "hashCode" -> {
                            return System.identityHashCode(proxy);
                        }
                        case "equals" -> {
                            return proxy == args[0];
                        }
                        default -> throw new UnsupportedOperationException("probe: unexpected DynamoDB call " + method.getName());
                    }
                });
    }
}
