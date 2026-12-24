package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.TransactionStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Identity 쪽 TransactWriteItems 진입점. 실제 구현은 공통 {@code foundation-dynamo}의 DynamoTransactions에 위임한다
 * (RPL-597). 이 클래스는 포트 계약을 지키기 위해 두 가지만 한다.
 *
 * <ul>
 *   <li>공통 실패 예외({@link TransactionStoreException})를 Identity 포트 예외({@link AccountStatusStoreException})로
 *       바꿔 던진다. 원인 예외는 그대로 붙인다.</li>
 *   <li>결과 분류 타입은 이 클래스의 중첩 타입({@link Outcome} 등)으로 돌려준다. 호출부 코드는 바뀌지 않는다.</li>
 * </ul>
 */
public final class DynamoTransactions {

    /** 계약 T28의 충돌 재시도 상한. 공통 모듈 값과 같다. */
    public static final int MAX_CONFLICT_ATTEMPTS =
            com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.MAX_CONFLICT_ATTEMPTS;

    /** 결과. 판정은 공통 모듈이 인덱스로 한다. */
    public sealed interface Outcome permits Committed, ConditionFailed, Conflict {
    }

    public record Committed() implements Outcome {
    }

    /** 가장 앞선 조건 실패 항목의 인덱스(요청 순서 기준). */
    public record ConditionFailed(int index) implements Outcome {
    }

    /** 같은 요청을 다시 보내도 된다는 뜻이다. 상한을 넘으면 호출자가 503으로 끝낸다. */
    public record Conflict() implements Outcome {
    }

    private final com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions common;

    public DynamoTransactions(DynamoDbClient dynamo, long retryDelayMillis) {
        this.common = new com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions(
                Objects.requireNonNull(dynamo), retryDelayMillis);
    }

    public static TransactWriteItem put(
            String table, Map<String, AttributeValue> item, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        return com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.put(
                table, item, condition, names, values);
    }

    public static TransactWriteItem update(
            String table, Map<String, AttributeValue> key, String updateExpression, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        return com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.update(
                table, key, updateExpression, condition, names, values);
    }

    public static TransactWriteItem check(
            String table, Map<String, AttributeValue> key, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        return com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.check(
                table, key, condition, names, values);
    }

    /** 자리표시자 검사. 공통 모듈과 같은 규칙이다. */
    public static void requireMatchingPlaceholders(
            Map<String, String> names, Map<String, AttributeValue> values, String... expressions) {
        com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.requireMatchingPlaceholders(
                names, values, expressions);
    }

    /** 한 번 실행한다. 실패는 Identity 포트 예외로 바꿔 던진다. */
    public Outcome execute(List<TransactWriteItem> items, String clientRequestToken) {
        return translate(() -> common.execute(items, clientRequestToken));
    }

    /** 충돌일 때만 같은 요청을 다시 보낸다. 실패는 Identity 포트 예외로 바꿔 던진다. */
    public Outcome executeWithRetry(List<TransactWriteItem> items, String clientRequestToken) {
        return translate(() -> common.executeWithRetry(items, clientRequestToken));
    }

    private static Outcome translate(Supplier<com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome> call) {
        com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome outcome;
        try {
            outcome = call.get();
        } catch (TransactionStoreException failure) {
            // 원인 예외(failure.getCause())를 그대로 붙여 진단 정보를 잃지 않는다.
            throw new AccountStatusStoreException(failure.getMessage(), failure);
        }
        if (outcome instanceof com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed) {
            return new Committed();
        }
        if (outcome instanceof com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed failed) {
            return new ConditionFailed(failed.index());
        }
        if (outcome instanceof com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Conflict) {
            return new Conflict();
        }
        throw new AccountStatusStoreException("unknown transaction outcome", null);
    }
}
