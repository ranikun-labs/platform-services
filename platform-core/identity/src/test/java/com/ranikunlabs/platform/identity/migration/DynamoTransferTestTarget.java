package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Delete;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 시험 전용 DynamoDB 대상 구현(RPL-601). 운영 연결 코드가 아니다. {@code src/test}에만 둔다.
 *
 * <p>identity 테이블은 pk·sk 키, account-status 테이블은 accountId 키다. 계정 소속 조회는 시험용 전체 스캔이다.
 * 되돌리기 삭제는 전체 항목 조건부 트랜잭션이지만, 조회와 삭제 사이의 틈은 시험 구현의 한계다(운영 구현 전제 아님).
 *
 * <p>값 변환: String ↔ S, Long ↔ N, Boolean ↔ BOOL. 그 밖의 타입은 거부한다.
 */
final class DynamoTransferTestTarget implements Target {

    private static final String ACCT = "ACCT#";
    private static final String REVOKE_PENDING = "REVOKE_PENDING#";

    private final DynamoDbClient client;
    private final String identityTable;
    private final String statusTable;
    int writeCalls;
    int deleteCalls;
    /** n번째 writeAllIfAbsent 호출(1부터)에서 쓰기 전에 실패한다. -1이면 실패하지 않는다. */
    int failWriteAt = -1;
    /** 0이면 기본 페이지 크기다. 양수면 스캔 한 번에 그만큼만 읽어 여러 페이지를 강제한다. */
    int scanLimit = 0;
    /** 되돌리기 삭제의 조건부 트랜잭션 직전에 호출된다. 조회·검사 뒤 값이 바뀌는 경우를 흉내 낸다. */
    Runnable beforeDeleteTransact = () -> { };

    DynamoTransferTestTarget(DynamoDbClient client, String identityTable, String statusTable) {
        this.client = Objects.requireNonNull(client, "client");
        this.identityTable = identityTable;
        this.statusTable = statusTable;
    }

    @Override
    public Optional<MigratedItem> get(Table table, String pk, String sk) {
        if (table == Table.ACCOUNT_STATUS) {
            return getItem(statusTable, Map.of("accountId", s(pk)), Table.ACCOUNT_STATUS, pk, null);
        }
        return getItem(identityTable, Map.of("pk", s(pk), "sk", s(sk)), Table.IDENTITY, pk, sk);
    }

    private Optional<MigratedItem> getItem(String tableName, Map<String, AttributeValue> key, Table table,
                                           String pk, String sk) {
        var response = client.getItem(GetItemRequest.builder().tableName(tableName).key(key).consistentRead(true).build());
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toItem(table, pk, sk, response.item()));
    }

    @Override
    public void writeAllIfAbsent(List<MigratedItem> items) {
        writeCalls++;
        if (writeCalls == failWriteAt) {
            throw new IllegalStateException("injected write failure");
        }
        List<TransactWriteItem> actions = new ArrayList<>();
        for (MigratedItem item : items) {
            Map<String, AttributeValue> row = new HashMap<>();
            for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
                row.put(attr.getKey(), av(attr.getValue()));
            }
            String keyName;
            if (item.table() == Table.ACCOUNT_STATUS) {
                keyName = "accountId";
                row.put("accountId", s(item.pk()));
            } else {
                keyName = "pk";
                row.put("pk", s(item.pk()));
                row.put("sk", s(item.sk()));
            }
            String table = item.table() == Table.ACCOUNT_STATUS ? statusTable : identityTable;
            actions.add(TransactWriteItem.builder().put(Put.builder().tableName(table).item(row)
                    .conditionExpression("attribute_not_exists(#k)")
                    .expressionAttributeNames(Map.of("#k", keyName)).build()).build());
        }
        // 한 계정 묶음은 전부 쓰거나 하나도 쓰지 않는다(TransactWriteItems).
        client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build());
    }

    @Override
    public List<MigratedItem> queryAccountItems(String accountId) {
        List<MigratedItem> out = new ArrayList<>();
        Optional<MigratedItem> status = get(Table.ACCOUNT_STATUS, accountId, null);
        status.ifPresent(out::add);
        Map<String, AttributeValue> values = Map.of(
                ":acct", s(ACCT + accountId),
                ":id", s(accountId),
                ":pend", s(REVOKE_PENDING + accountId));
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder scan = ScanRequest.builder().tableName(identityTable)
                    .filterExpression("begins_with(#pk, :acct) OR #acc = :id OR begins_with(#pk, :pend) OR begins_with(#sk, :pend)")
                    .expressionAttributeNames(Map.of("#pk", "pk", "#sk", "sk", "#acc", "accountId"))
                    .expressionAttributeValues(values)
                    .consistentRead(true);
            if (startKey != null) {
                scan.exclusiveStartKey(startKey);
            }
            var page = client.scan(scan.build());
            for (Map<String, AttributeValue> row : page.items()) {
                out.add(toItem(Table.IDENTITY, row.get("pk").s(), row.get("sk").s(), row));
            }
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        return out;
    }

    @Override
    public Set<String> listAccountIds() {
        Set<String> ids = new HashSet<>();
        for (Map<String, AttributeValue> row : scanAll(statusTable)) {
            ids.add(row.get("accountId").s());
        }
        for (Map<String, AttributeValue> row : scanAll(identityTable)) {
            String pk = row.get("pk").s();
            if (pk.startsWith(ACCT)) {
                ids.add(pk.substring(ACCT.length()));
            }
        }
        return ids;
    }

    @Override
    public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
        deleteCalls++;
        List<MigratedItem> current = queryAccountItems(accountId);
        if (current.stream().anyMatch(IdentityTransferRunner::isRevocationMarked)) {
            return false;
        }
        if (current.size() != expected.size() || !new HashSet<>(current).equals(new HashSet<>(expected))) {
            return false;
        }
        List<TransactWriteItem> actions = new ArrayList<>();
        for (MigratedItem item : expected) {
            Map<String, AttributeValue> key = new HashMap<>();
            Map<String, String> names = new HashMap<>();
            Map<String, AttributeValue> vals = new HashMap<>();
            List<String> conds = new ArrayList<>();
            String table;
            if (item.table() == Table.ACCOUNT_STATUS) {
                table = statusTable;
                key.put("accountId", s(item.pk()));
                names.put("#k", "accountId");
                conds.add("attribute_exists(#k)");
            } else {
                table = identityTable;
                key.put("pk", s(item.pk()));
                key.put("sk", s(item.sk()));
                names.put("#k", "pk");
                conds.add("attribute_exists(#k)");
            }
            int i = 0;
            for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
                names.put("#a" + i, attr.getKey());
                vals.put(":v" + i, av(attr.getValue()));
                conds.add("#a" + i + " = :v" + i);
                i++;
            }
            if (item.table() == Table.ACCOUNT_STATUS) {
                // 기대하지 않은 회수 관련 속성이 조회 뒤에 생겼으면 지우지 않는다(조건식으로 막는다).
                int j = 0;
                for (String name : List.of("revokedAfter", "mcpRevokedAfter", "devAiAccess", "withdrawnAt")) {
                    if (!item.attributes().containsKey(name)) {
                        names.put("#r" + j, name);
                        conds.add("attribute_not_exists(#r" + j + ")");
                        j++;
                    }
                }
            }
            Delete.Builder delete = Delete.builder().tableName(table).key(key)
                    .conditionExpression(String.join(" AND ", conds)).expressionAttributeNames(names);
            if (!vals.isEmpty()) {
                delete.expressionAttributeValues(vals);
            }
            actions.add(TransactWriteItem.builder().delete(delete.build()).build());
        }
        try {
            beforeDeleteTransact.run();
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build());
        } catch (TransactionCanceledException e) {
            return false;
        }
        return true;
    }

    String identityTableName() {
        return identityTable;
    }

    String statusTableName() {
        return statusTable;
    }

    /** 현재 테이블 전체 내용을 {@code table|pk|sk} 키로 묶는다(시험 비교용). */
    Map<String, MigratedItem> snapshot() {
        Map<String, MigratedItem> out = new LinkedHashMap<>();
        for (Map<String, AttributeValue> row : scanAll(identityTable)) {
            MigratedItem item = toItem(Table.IDENTITY, row.get("pk").s(), row.get("sk").s(), row);
            out.put(item.table() + "|" + item.pk() + "|" + item.sk(), item);
        }
        for (Map<String, AttributeValue> row : scanAll(statusTable)) {
            MigratedItem item = toItem(Table.ACCOUNT_STATUS, row.get("accountId").s(), null, row);
            out.put(item.table() + "|" + item.pk() + "|" + item.sk(), item);
        }
        return out;
    }

    private List<Map<String, AttributeValue>> scanAll(String table) {
        List<Map<String, AttributeValue>> rows = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder scan = ScanRequest.builder().tableName(table).consistentRead(true);
            if (scanLimit > 0) {
                scan.limit(scanLimit);
            }
            if (startKey != null) {
                scan.exclusiveStartKey(startKey);
            }
            var page = client.scan(scan.build());
            rows.addAll(page.items());
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        return rows;
    }

    /** 키 속성은 identity 테이블에서만 뺀다. account-status의 accountId는 원래 속성이기도 하다. */
    private static MigratedItem toItem(Table table, String pk, String sk, Map<String, AttributeValue> row) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        for (Map.Entry<String, AttributeValue> e : row.entrySet()) {
            if (table == Table.IDENTITY && ("pk".equals(e.getKey()) || "sk".equals(e.getKey()))) {
                continue;
            }
            attrs.put(e.getKey(), plain(e.getValue()));
        }
        return new MigratedItem(table, pk, table == Table.ACCOUNT_STATUS ? null : sk, attrs);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue av(Object value) {
        if (value instanceof String str) {
            return AttributeValue.builder().s(str).build();
        }
        if (value instanceof Long number) {
            return AttributeValue.builder().n(number.toString()).build();
        }
        if (value instanceof Boolean bool) {
            return AttributeValue.builder().bool(bool).build();
        }
        throw new IllegalArgumentException("unsupported attribute type");
    }

    private static Object plain(AttributeValue value) {
        if (value.s() != null) {
            return value.s();
        }
        if (value.n() != null) {
            return Long.parseLong(value.n());
        }
        if (value.bool() != null) {
            return value.bool();
        }
        throw new TransferException("시험 대상: 지원하지 않는 속성 타입");
    }
}
