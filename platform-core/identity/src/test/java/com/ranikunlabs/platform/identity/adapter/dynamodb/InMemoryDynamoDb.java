package com.ranikunlabs.platform.identity.adapter.dynamodb;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 시험용 메모리 DynamoDB. DynamoDB Local 대신 쓴다(Docker 소켓이 없는 환경에서도 돈다).
 *
 * <p>조건식·갱신식을 문자열 그대로 해석한다. 지원 범위는 어댑터가 쓰는 것뿐이다: attribute_exists,
 * attribute_not_exists, 비교 = &lt;&gt; &lt; &gt; &lt;= &gt;=, AND·OR·괄호, 갱신 SET. 정의되지 않은 #이름·:값은 실패한다.
 *
 * <p>모든 쓰기는 한 락 아래에서 일어나므로 트랜잭션은 원자적이다. 커밋마다 순번을 올리고 행마다 마지막 커밋 순번을 기록한다.
 */
final class InMemoryDynamoDb implements DynamoDbClient {

    enum FaultKind { THROW_BEFORE_COMMIT, COMMIT_THEN_THROW, CONFLICT }

    /** 다음 트랜잭션 한 번에 거는 장애. beforeConflict는 충돌 직전에 실행된다(다른 요청이 먼저 쓴 상황 흉내). */
    record Fault(FaultKind kind, RuntimeException error, Runnable beforeConflict) {
    }

    private final Map<String, List<String>> keyAttributes;
    private final Map<String, Map<String, Map<String, AttributeValue>>> tables = new HashMap<>();
    private final Map<String, Map<String, Long>> committedAt = new HashMap<>();
    private final Deque<Fault> faults = new ArrayDeque<>();
    private long sequence;
    private int transactCalls;
    private String failingPutTable;

    /** @param keyAttributes 테이블 이름 → 키 속성 이름 목록 */
    InMemoryDynamoDb(Map<String, List<String>> keyAttributes) {
        this.keyAttributes = Map.copyOf(keyAttributes);
    }

    // ---- 시험 보조 ---------------------------------------------------------------------

    synchronized void inject(Fault fault) {
        faults.add(fault);
    }

    /** 이 테이블의 다음 단일 PutItem 한 번을 저장 전에 실패시킨다. */
    synchronized void failNextPut(String table) {
        failingPutTable = table;
    }

    synchronized int transactCalls() {
        return transactCalls;
    }

    synchronized long currentSequence() {
        return sequence;
    }

    /** 시험 준비용 직접 쓰기. 커밋 순번을 올리고 새 순번을 돌려준다. */
    synchronized long putRaw(String table, Map<String, AttributeValue> item) {
        String key = keyString(table, item);
        tables.computeIfAbsent(table, t -> new HashMap<>()).put(key, new HashMap<>(item));
        return record(table, key);
    }

    /** 시험 준비용 속성 설정(행이 없으면 키와 함께 만든다). 새 순번을 돌려준다. */
    synchronized long setAttribute(String table, Map<String, AttributeValue> key, String name, AttributeValue value) {
        String keyString = keyString(table, key);
        Map<String, AttributeValue> item = tables.computeIfAbsent(table, t -> new HashMap<>())
                .computeIfAbsent(keyString, k -> new HashMap<>(key));
        item.put(name, value);
        return record(table, keyString);
    }

    synchronized void remove(String table, Map<String, AttributeValue> key) {
        tables.getOrDefault(table, Map.of()).remove(keyString(table, key));
    }

    synchronized Map<String, AttributeValue> item(String table, Map<String, AttributeValue> key) {
        Map<String, AttributeValue> item = tables.getOrDefault(table, Map.of()).get(keyString(table, key));
        return item == null ? null : Map.copyOf(item);
    }

    synchronized List<Map<String, AttributeValue>> items(String table) {
        return tables.getOrDefault(table, Map.of()).values().stream().map(Map::copyOf).toList();
    }

    synchronized int itemCount(String table) {
        return tables.getOrDefault(table, Map.of()).size();
    }

    /** 행의 마지막 커밋 순번. 행이 없으면 -1이다. */
    synchronized long committedSequence(String table, Map<String, AttributeValue> key) {
        return committedAt.getOrDefault(table, Map.of()).getOrDefault(keyString(table, key), -1L);
    }

    /** 저장된 모든 문자열 값. 원문 토큰이 저장되지 않았는지 확인할 때 쓴다. */
    synchronized List<String> allStringValues() {
        List<String> values = new ArrayList<>();
        for (Map<String, Map<String, AttributeValue>> table : tables.values()) {
            for (Map<String, AttributeValue> item : table.values()) {
                for (AttributeValue value : item.values()) {
                    if (value.s() != null) {
                        values.add(value.s());
                    }
                }
            }
        }
        return values;
    }

    /** SDK 실패를 흉내 낼 때 쓴다. */
    static SdkClientException sdkFailure(String message) {
        return SdkClientException.builder().message(message).build();
    }

    // ---- DynamoDbClient --------------------------------------------------------------

    @Override
    public synchronized GetItemResponse getItem(GetItemRequest request) {
        Map<String, AttributeValue> item = tables.getOrDefault(request.tableName(), Map.of())
                .get(keyString(request.tableName(), request.key()));
        return GetItemResponse.builder().item(item == null ? Map.of() : Map.copyOf(item)).build();
    }

    /**
     * 실제 엔진처럼 빈 식 맵을 거부한다. 빈 ExpressionAttributeNames/Values는 ValidationException이다
     * (RPL-446 실제 엔진 시험에서 확인). 이전 인메모리 대체는 이를 통과시켜 결함을 숨겼다.
     */
    private static void rejectEmptyExpressionMaps(
            boolean namesSent, Map<String, String> names, boolean valuesSent, Map<String, AttributeValue> values) {
        // SDK 게터는 미설정 필드에 빈 자동 맵을 돌려주므로, 실제로 요청에 실린 필드만 has* 플래그로 본다.
        if (namesSent && names.isEmpty()) {
            throw DynamoDbException.builder().message("ExpressionAttributeNames must not be empty").build();
        }
        if (valuesSent && values.isEmpty()) {
            throw DynamoDbException.builder().message("ExpressionAttributeValues must not be empty").build();
        }
    }

    @Override
    public synchronized PutItemResponse putItem(PutItemRequest request) {
        rejectEmptyExpressionMaps(request.hasExpressionAttributeNames(), request.expressionAttributeNames(),
                request.hasExpressionAttributeValues(), request.expressionAttributeValues());
        String table = request.tableName();
        if (table.equals(failingPutTable)) {
            failingPutTable = null;
            throw sdkFailure("put failed");
        }
        String key = keyString(table, request.item());
        Map<String, AttributeValue> current = tables.getOrDefault(table, Map.of()).get(key);
        if (request.conditionExpression() != null && !new Evaluator(request.expressionAttributeNames(),
                request.expressionAttributeValues()).condition(request.conditionExpression(), current)) {
            throw ConditionalCheckFailedException.builder().message("condition failed").build();
        }
        tables.computeIfAbsent(table, t -> new HashMap<>()).put(key, new HashMap<>(request.item()));
        record(table, key);
        return PutItemResponse.builder().build();
    }

    @Override
    public synchronized UpdateItemResponse updateItem(UpdateItemRequest request) {
        rejectEmptyExpressionMaps(request.hasExpressionAttributeNames(), request.expressionAttributeNames(),
                request.hasExpressionAttributeValues(), request.expressionAttributeValues());
        String table = request.tableName();
        String key = keyString(table, request.key());
        Map<String, AttributeValue> current = tables.getOrDefault(table, Map.of()).get(key);
        Evaluator evaluator = new Evaluator(request.expressionAttributeNames(), request.expressionAttributeValues());
        if (request.conditionExpression() != null
                && !evaluator.condition(request.conditionExpression(), current)) {
            throw ConditionalCheckFailedException.builder().message("condition failed").build();
        }
        // ReturnValues=ALL_OLD면 갱신 전 항목을 돌려준다(실제 엔진과 같다). 행이 없었으면 속성이 없다.
        Map<String, AttributeValue> old = current == null ? Map.of() : Map.copyOf(current);
        Map<String, AttributeValue> target = current == null ? new HashMap<>(request.key()) : current;
        evaluator.applySet(request.updateExpression(), target);
        tables.computeIfAbsent(table, t -> new HashMap<>()).put(key, target);
        record(table, key);
        // ALL_NEW면 갱신 뒤 항목이다.
        return request.returnValues() == ReturnValue.ALL_NEW ? UpdateItemResponse.builder().attributes(Map.copyOf(target)).build()
                : request.returnValues() == ReturnValue.ALL_OLD
                ? UpdateItemResponse.builder().attributes(old).build()
                : UpdateItemResponse.builder().build();
    }

    @Override
    public synchronized DeleteItemResponse deleteItem(DeleteItemRequest request) {
        rejectEmptyExpressionMaps(request.hasExpressionAttributeNames(), request.expressionAttributeNames(),
                request.hasExpressionAttributeValues(), request.expressionAttributeValues());
        String table = request.tableName();
        String key = keyString(table, request.key());
        Map<String, AttributeValue> current = tables.getOrDefault(table, Map.of()).get(key);
        if (request.conditionExpression() != null && !new Evaluator(request.expressionAttributeNames(),
                request.expressionAttributeValues()).condition(request.conditionExpression(), current)) {
            throw ConditionalCheckFailedException.builder().message("condition failed").build();
        }
        tables.getOrDefault(table, new HashMap<>()).remove(key);
        return DeleteItemResponse.builder().build();
    }

    @Override
    public synchronized TransactWriteItemsResponse transactWriteItems(TransactWriteItemsRequest request) {
        transactCalls++;
        Fault fault = faults.poll();
        if (fault != null && fault.kind() == FaultKind.THROW_BEFORE_COMMIT) {
            throw fault.error();
        }
        if (fault != null && fault.kind() == FaultKind.CONFLICT) {
            if (fault.beforeConflict() != null) {
                fault.beforeConflict().run();
            }
            throw TransactionConflictException.builder().message("transaction conflict").build();
        }

        List<TransactWriteItem> items = request.transactItems();
        List<CancellationReason> reasons = new ArrayList<>();
        boolean failed = false;
        for (TransactWriteItem write : items) {
            boolean ok = evaluateItem(write);
            failed |= !ok;
            reasons.add(CancellationReason.builder().code(ok ? "None" : "ConditionalCheckFailed").build());
        }
        if (failed) {
            throw (TransactionCanceledException) TransactionCanceledException.builder()
                    .message("transaction canceled")
                    .cancellationReasons(reasons)
                    .build();
        }
        for (TransactWriteItem write : items) {
            applyItem(write);
        }
        if (fault != null && fault.kind() == FaultKind.COMMIT_THEN_THROW) {
            throw fault.error();
        }
        return TransactWriteItemsResponse.builder().build();
    }

    @Override
    public String serviceName() {
        return "dynamodb";
    }

    @Override
    public void close() {
        // 메모리 상태만 쓰므로 할 일이 없다.
    }

    // ---- 내부 --------------------------------------------------------------------------

    private boolean evaluateItem(TransactWriteItem write) {
        if (write.put() != null) {
            rejectEmptyExpressionMaps(write.put().hasExpressionAttributeNames(), write.put().expressionAttributeNames(),
                    write.put().hasExpressionAttributeValues(), write.put().expressionAttributeValues());
            var put = write.put();
            Map<String, AttributeValue> current = find(put.tableName(), put.item());
            if (put.conditionExpression() == null) {
                return true;
            }
            return new Evaluator(put.expressionAttributeNames(), put.expressionAttributeValues())
                    .condition(put.conditionExpression(), current);
        }
        if (write.update() != null) {
            var update = write.update();
            rejectEmptyExpressionMaps(update.hasExpressionAttributeNames(), update.expressionAttributeNames(),
                    update.hasExpressionAttributeValues(), update.expressionAttributeValues());
            Map<String, AttributeValue> current = find(update.tableName(), update.key());
            // 갱신에는 조건이 없어도 된다(실제 엔진과 같다).
            return update.conditionExpression() == null
                    || new Evaluator(update.expressionAttributeNames(), update.expressionAttributeValues())
                    .condition(update.conditionExpression(), current);
        }
        if (write.conditionCheck() != null) {
            var check = write.conditionCheck();
            rejectEmptyExpressionMaps(check.hasExpressionAttributeNames(), check.expressionAttributeNames(),
                    check.hasExpressionAttributeValues(), check.expressionAttributeValues());
            Map<String, AttributeValue> current = find(check.tableName(), check.key());
            return new Evaluator(check.expressionAttributeNames(), check.expressionAttributeValues())
                    .condition(check.conditionExpression(), current);
        }
        throw new IllegalArgumentException("unsupported transact item");
    }

    private void applyItem(TransactWriteItem write) {
        if (write.put() != null) {
            var put = write.put();
            String key = keyString(put.tableName(), put.item());
            tables.computeIfAbsent(put.tableName(), t -> new HashMap<>()).put(key, new HashMap<>(put.item()));
            record(put.tableName(), key);
        } else if (write.update() != null) {
            var update = write.update();
            String key = keyString(update.tableName(), update.key());
            Map<String, AttributeValue> current = tables.getOrDefault(update.tableName(), Map.of()).get(key);
            Map<String, AttributeValue> target = current == null ? new HashMap<>(update.key()) : current;
            new Evaluator(update.expressionAttributeNames(), update.expressionAttributeValues())
                    .applySet(update.updateExpression(), target);
            tables.computeIfAbsent(update.tableName(), t -> new HashMap<>()).put(key, target);
            record(update.tableName(), key);
        }
        // ConditionCheck는 쓰지 않는다.
    }

    private Map<String, AttributeValue> find(String table, Map<String, AttributeValue> key) {
        return tables.getOrDefault(table, Map.of()).get(keyString(table, key));
    }

    private long record(String table, String key) {
        sequence++;
        committedAt.computeIfAbsent(table, t -> new HashMap<>()).put(key, sequence);
        return sequence;
    }

    private String keyString(String table, Map<String, AttributeValue> item) {
        List<String> names = keyAttributes.get(table);
        if (names == null) {
            throw new IllegalArgumentException("unknown table in the fake: " + table);
        }
        TreeMap<String, String> parts = new TreeMap<>();
        for (String name : names) {
            AttributeValue value = item.get(name);
            if (value == null) {
                throw new IllegalArgumentException("key attribute missing: " + name);
            }
            parts.put(name, value.s() != null ? value.s() : "n:" + value.n());
        }
        return parts.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("|"));
    }

    /** 조건식·갱신식 해석기. 재귀 하강이며 AND가 OR보다 강하다(DynamoDB 규칙). */
    private static final class Evaluator {
        private final Map<String, String> names;
        private final Map<String, AttributeValue> values;
        private String src;
        private int pos;
        private Map<String, AttributeValue> item;

        Evaluator(Map<String, String> names, Map<String, AttributeValue> values) {
            this.names = names == null ? Map.of() : names;
            this.values = values == null ? Map.of() : values;
        }

        boolean condition(String expression, Map<String, AttributeValue> currentItem) {
            this.src = expression;
            this.pos = 0;
            this.item = currentItem;
            boolean result = or();
            skipSpaces();
            if (pos != src.length()) {
                throw new IllegalArgumentException("unexpected token at " + pos + " in " + src);
            }
            return result;
        }

        void applySet(String expression, Map<String, AttributeValue> target) {
            // 지원: "SET a = :v, ..." 와 "REMOVE a[, b] SET ..." 혼합(재개방 경로가 쓴다).
            String setPart = expression;
            if (expression.startsWith("ADD ")) {
                // 지원: "ADD a :n[, b :m] [SET ...]". 숫자 가산이며 속성이 없으면 0에서 시작한다(RPL-450 IP 카운터가 쓴다).
                int set = expression.indexOf(" SET ");
                String addPart = set < 0 ? expression.substring(4) : expression.substring(4, set);
                for (String addition : addPart.split(",")) {
                    String[] parts = addition.trim().split("\\s+");
                    if (parts.length != 2) {
                        throw new IllegalArgumentException("bad ADD clause: " + addition);
                    }
                    String attribute = name(parts[0]);
                    long delta = Long.parseLong(value(parts[1]).n());
                    AttributeValue current = target.get(attribute);
                    long base = current == null ? 0 : Long.parseLong(current.n());
                    target.put(attribute, AttributeValue.builder().n(Long.toString(base + delta)).build());
                }
                setPart = set < 0 ? "" : expression.substring(set + 1);
                if (setPart.isEmpty()) {
                    return;
                }
            } else if (expression.startsWith("REMOVE ")) {
                int set = expression.indexOf(" SET ");
                String removePart = set < 0 ? expression.substring(7) : expression.substring(7, set);
                for (String attribute : removePart.split(",")) {
                    target.remove(name(attribute.trim()));
                }
                setPart = set < 0 ? "" : expression.substring(set + 1);
                if (setPart.isEmpty()) {
                    return;
                }
            }
            if (!setPart.startsWith("SET ")) {
                throw new IllegalArgumentException("unsupported update expression: " + expression);
            }
            for (String assignment : setPart.substring(4).split(",")) {
                String[] sides = assignment.trim().split("=");
                if (sides.length != 2) {
                    throw new IllegalArgumentException("bad assignment: " + assignment);
                }
                String rhs = sides[1].trim();
                if (rhs.contains(" + ")) {
                    // 지원: "#a + :one" 형태의 숫자 증가(원자적 시도 예약이 쓴다).
                    long sum = 0;
                    for (String term : rhs.split(" \\+ ")) {
                        String t = term.trim();
                        AttributeValue operand = t.startsWith("#") ? target.get(name(t)) : value(t);
                        sum += operand == null ? 0 : Long.parseLong(operand.n());
                    }
                    target.put(name(sides[0].trim()), AttributeValue.builder().n(Long.toString(sum)).build());
                } else {
                    target.put(name(sides[0].trim()), value(rhs));
                }
            }
        }

        private boolean or() {
            boolean result = and();
            while (eatKeyword("OR")) {
                boolean right = and();
                result = result || right;
            }
            return result;
        }

        private boolean and() {
            boolean result = primary();
            while (eatKeyword("AND")) {
                boolean right = primary();
                result = result && right;
            }
            return result;
        }

        private boolean primary() {
            skipSpaces();
            if (peek() == '(') {
                pos++;
                boolean inner = or();
                expect(')');
                return inner;
            }
            if (eatFunction("attribute_not_exists")) {
                String attribute = operandName();
                expect(')');
                return item == null || !item.containsKey(attribute);
            }
            if (eatFunction("attribute_exists")) {
                String attribute = operandName();
                expect(')');
                return item != null && item.containsKey(attribute);
            }
            AttributeValue left = operand();
            String op = operator();
            AttributeValue right = operand();
            return compare(left, op, right);
        }

        private AttributeValue operand() {
            skipSpaces();
            if (peek() == '#') {
                // 항목이 없어도 토큰은 소비해야 한다(소비하지 않으면 뒤 연산자 해석이 어긋난다).
                String attribute = name(token());
                return item == null ? null : item.get(attribute);
            }
            if (peek() == ':') {
                return value(token());
            }
            throw new IllegalArgumentException("operand expected at " + pos + " in " + src);
        }

        private String operandName() {
            skipSpaces();
            if (peek() != '#') {
                throw new IllegalArgumentException("name expected at " + pos + " in " + src);
            }
            return name(token());
        }

        private String operator() {
            skipSpaces();
            for (String op : new String[] {"<>", "<=", ">=", "=", "<", ">"}) {
                if (src.startsWith(op, pos)) {
                    pos += op.length();
                    return op;
                }
            }
            throw new IllegalArgumentException("operator expected at " + pos + " in " + src);
        }

        private String name(String token) {
            String resolved = names.get(token);
            if (resolved == null) {
                throw new IllegalArgumentException("ExpressionAttributeNames has no " + token);
            }
            return resolved;
        }

        private AttributeValue value(String token) {
            AttributeValue resolved = values.get(token);
            if (resolved == null) {
                throw new IllegalArgumentException("ExpressionAttributeValues has no " + token);
            }
            return resolved;
        }

        private static boolean compare(AttributeValue left, String op, AttributeValue right) {
            if ("<>".equals(op)) {
                return !java.util.Objects.equals(left, right);
            }
            if (left == null || right == null) {
                return false;
            }
            if (left.n() != null && right.n() != null) {
                int cmp = Long.compare(Long.parseLong(left.n()), Long.parseLong(right.n()));
                return switch (op) {
                    case "=" -> cmp == 0;
                    case "<" -> cmp < 0;
                    case ">" -> cmp > 0;
                    case "<=" -> cmp <= 0;
                    case ">=" -> cmp >= 0;
                    default -> throw new IllegalArgumentException(op);
                };
            }
            return left.s() != null && right.s() != null && "=".equals(op) && left.s().equals(right.s());
        }

        private boolean eatFunction(String fn) {
            skipSpaces();
            if (src.startsWith(fn + "(", pos)) {
                pos += fn.length() + 1;
                return true;
            }
            return false;
        }

        private boolean eatKeyword(String keyword) {
            skipSpaces();
            int end = pos + keyword.length();
            if (src.startsWith(keyword, pos) && (end == src.length() || !Character.isLetterOrDigit(src.charAt(end)))) {
                pos = end;
                return true;
            }
            return false;
        }

        private String token() {
            skipSpaces();
            int start = pos;
            if (pos < src.length() && (src.charAt(pos) == '#' || src.charAt(pos) == ':')) {
                pos++;
            }
            while (pos < src.length() && (Character.isLetterOrDigit(src.charAt(pos)) || src.charAt(pos) == '_')) {
                pos++;
            }
            if (start == pos) {
                throw new IllegalArgumentException("token expected at " + pos + " in " + src);
            }
            return src.substring(start, pos);
        }

        private char peek() {
            return pos < src.length() ? src.charAt(pos) : '\0';
        }

        private void expect(char expected) {
            skipSpaces();
            if (peek() != expected) {
                throw new IllegalArgumentException("'" + expected + "' expected at " + pos + " in " + src);
            }
            pos++;
        }

        private void skipSpaces() {
            while (pos < src.length() && src.charAt(pos) == ' ') {
                pos++;
            }
        }
    }
}
