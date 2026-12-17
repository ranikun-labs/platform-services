package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 공통 TransactWriteItems 어댑터 (YOU-CORE 항목 1·2 공유).
 *
 * <ul>
 *   <li>조건식의 {@code #이름}·{@code :값} 자리표시자는 Names/Values와 1:1이어야 한다. 빠지거나 남으면
 *       요청을 보내기 전에 {@link IllegalArgumentException}으로 막는다(프로그래밍 오류).</li>
 *   <li>취소 원인은 {@code CancellationReasons}의 인덱스로만 판정한다. 재조회로 원인을 추정하지 않는다.</li>
 *   <li>{@code TransactionConflict}만 같은 요청(같은 ClientRequestToken)으로 최대 3회, 간격을 두고 재시도한다.</li>
 *   <li>그 밖의 SDK 실패는 {@link AccountStatusStoreException}으로 끝낸다(fail-closed).</li>
 * </ul>
 */
public final class DynamoTransactions {

    /** 계약 T28의 충돌 재시도 상한과 같다. */
    public static final int MAX_CONFLICT_ATTEMPTS = 3;

    private static final String NONE = "None";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String CONFLICT = "TransactionConflict";
    private static final Pattern NAME_TOKEN = Pattern.compile("#[A-Za-z0-9_]+");
    private static final Pattern VALUE_TOKEN = Pattern.compile(":[A-Za-z0-9_]+");

    /** 결과. 판정은 인덱스로만 한다. */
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

    private final DynamoDbClient dynamo;
    private final long retryDelayMillis;

    public DynamoTransactions(DynamoDbClient dynamo, long retryDelayMillis) {
        if (retryDelayMillis < 0) {
            throw new IllegalArgumentException("retryDelayMillis must not be negative");
        }
        this.dynamo = Objects.requireNonNull(dynamo);
        this.retryDelayMillis = retryDelayMillis;
    }

    public static TransactWriteItem put(
            String table, Map<String, AttributeValue> item, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        requireMatchingPlaceholders(names, values, condition);
        return TransactWriteItem.builder().put(Put.builder()
                .tableName(table)
                .item(item)
                .conditionExpression(condition)
                .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                .build()).build();
    }

    public static TransactWriteItem update(
            String table, Map<String, AttributeValue> key, String updateExpression, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        requireMatchingPlaceholders(names, values, updateExpression, condition);
        return TransactWriteItem.builder().update(Update.builder()
                .tableName(table)
                .key(key)
                .updateExpression(updateExpression)
                .conditionExpression(condition)
                .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                .build()).build();
    }

    public static TransactWriteItem check(
            String table, Map<String, AttributeValue> key, String condition,
            Map<String, String> names, Map<String, AttributeValue> values) {
        requireMatchingPlaceholders(names, values, condition);
        return TransactWriteItem.builder().conditionCheck(ConditionCheck.builder()
                .tableName(table)
                .key(key)
                .conditionExpression(condition)
                .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                .build()).build();
    }

    /**
     * 조건식·갱신식에 쓰인 {@code #이름}과 {@code :값}이 Names/Values 키와 정확히 일치하는지 확인한다.
     * 단일 항목 요청(UpdateItem 등)에도 같은 검사를 쓴다.
     */
    public static void requireMatchingPlaceholders(
            Map<String, String> names, Map<String, AttributeValue> values, String... expressions) {
        Set<String> usedNames = new HashSet<>();
        Set<String> usedValues = new HashSet<>();
        for (String expression : expressions) {
            if (expression == null || expression.isBlank()) {
                throw new IllegalArgumentException("expression must not be blank");
            }
            collect(NAME_TOKEN, expression, usedNames);
            collect(VALUE_TOKEN, expression, usedValues);
        }
        Set<String> definedNames = names == null ? Set.of() : names.keySet();
        Set<String> definedValues = values == null ? Set.of() : values.keySet();
        if (!usedNames.equals(definedNames)) {
            throw new IllegalArgumentException(
                    "expression names " + usedNames + " do not match ExpressionAttributeNames " + definedNames);
        }
        if (!usedValues.equals(definedValues)) {
            throw new IllegalArgumentException(
                    "expression values " + usedValues + " do not match ExpressionAttributeValues " + definedValues);
        }
    }

    private static void collect(Pattern pattern, String expression, Set<String> into) {
        Matcher matcher = pattern.matcher(expression);
        while (matcher.find()) {
            into.add(matcher.group());
        }
    }

    /** 한 번 실행한다. 취소 원인을 인덱스로 해석한다. */
    public Outcome execute(List<TransactWriteItem> items, String clientRequestToken) {
        Objects.requireNonNull(items);
        if (items.isEmpty() || items.size() > 100) {
            throw new IllegalArgumentException("a transaction needs 1 to 100 items");
        }
        try {
            dynamo.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(items)
                    .clientRequestToken(clientRequestToken)
                    .build());
            return new Committed();
        } catch (TransactionCanceledException canceled) {
            return classify(canceled, items.size());
        } catch (TransactionConflictException conflict) {
            return new Conflict();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("transaction write failed", failure);
        }
    }

    /**
     * 충돌일 때만 같은 요청을 다시 보낸다(같은 ClientRequestToken이므로 멱등). 상한 뒤에는 마지막
     * {@link Conflict}를 돌려준다.
     */
    public Outcome executeWithRetry(List<TransactWriteItem> items, String clientRequestToken) {
        Outcome outcome = execute(items, clientRequestToken);
        for (int attempt = 2; attempt <= MAX_CONFLICT_ATTEMPTS && outcome instanceof Conflict; attempt++) {
            sleepBeforeRetry();
            outcome = execute(items, clientRequestToken);
        }
        return outcome;
    }

    private Outcome classify(TransactionCanceledException canceled, int size) {
        List<CancellationReason> reasons = canceled.cancellationReasons();
        if (reasons == null || reasons.size() != size) {
            // 원인 목록이 요청과 맞지 않으면 어떤 항목이 실패했는지 알 수 없다. 거부하고 끝낸다.
            throw new AccountStatusStoreException("cancellation reasons do not match the request", canceled);
        }
        int firstConditionFailed = -1;
        boolean conflict = false;
        boolean other = false;
        for (int i = 0; i < size; i++) {
            String code = reasons.get(i).code();
            if (code == null || NONE.equals(code)) {
                continue;
            }
            if (CONDITION_FAILED.equals(code)) {
                if (firstConditionFailed < 0) {
                    firstConditionFailed = i;
                }
            } else if (CONFLICT.equals(code)) {
                conflict = true;
            } else {
                other = true;
            }
        }
        if (firstConditionFailed >= 0) {
            return new ConditionFailed(firstConditionFailed);
        }
        if (other) {
            throw new AccountStatusStoreException("transaction cancelled by a storage error", canceled);
        }
        if (conflict) {
            return new Conflict();
        }
        throw new AccountStatusStoreException("transaction cancelled without a reason", canceled);
    }

    private void sleepBeforeRetry() {
        if (retryDelayMillis == 0) {
            return;
        }
        try {
            Thread.sleep(retryDelayMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AccountStatusStoreException("interrupted while retrying a transaction", interrupted);
        }
    }
}
