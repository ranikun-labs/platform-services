package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import software.amazon.awssdk.core.exception.SdkException;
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
 * 이관 대상의 DynamoDB 구현(RPL-601). 테이블 이름과 클라이언트는 호출자가 준다. 이 클래스는 Spring Bean이 아니고,
 * 실행 진입점도 없고, 기본 AWS 자격 증명이나 리전을 만들지 않는다. 이 클래스를 쓰는 코드가 없으면 실행되지 않는다.
 *
 * <p>조건식(시험용 구현과 같은 계약):
 * <ul>
 *   <li>생성: 한 트랜잭션에 모든 항목을 넣고, 항목마다 키가 없어야 한다({@code attribute_not_exists}). 하나라도 있으면 아무것도 쓰지 않는다.</li>
 *   <li>삭제: 기대 항목마다 키가 있고 모든 기대 속성 값이 같아야 한다. 상태 항목에는 기대하지 않은 회수 속성
 *       ({@code revokedAfter}, {@code mcpRevokedAfter}, {@code devAiAccess}, {@code withdrawnAt})이 없어야 한다.
 *       다른 항목에 새 속성이 생기는 경우와 새 항목이 생기는 경우는 이 조건식으로 막지 못한다. 쓰기 동결이 필요하다(계약 문서 3.7).</li>
 * </ul>
 *
 * <p>재시도 원칙: 결과를 모르는 쓰기는 이 클래스가 다시 하지 않는다. 생성이나 삭제가 결과를 알 수 없이 실패하면
 * {@link TransferException}으로 멈추고, 실행기는 "결과 불명"으로 보고한다. 재실행은 사람이 한다(재실행하면 이미 같음 또는 이미 없음으로 센다).
 * SDK 자동 재시도는 끄지 않는다. 근거: 두 쓰기 모두 조건부라서 재시도가 두 번 적용되지 않는다. 앞선 시도가 성공했으면
 * 재시도는 조건 실패({@link TransactionCanceledException})로 돌아오고, 이 클래스는 그때 그룹을 다시 읽어 결과를 구분한다.
 * 운영 클라이언트의 재시도 횟수는 이 클래스 밖에서 정해지므로 운영 설정에서 따로 확인해야 한다.
 *
 * <p>로그와 예외 메시지에는 계정 식별자·값을 담지 않는다. 고정 문구만 쓴다.
 */
public final class DynamoIdentityTransferTarget implements Target {

    /** DynamoDB 한 트랜잭션의 최대 항목 수. */
    public static final int MAX_TRANSACT_ITEMS = 100;
    static final List<String> REVOCATION_ATTRIBUTES = List.of("revokedAfter", "mcpRevokedAfter", "devAiAccess", "withdrawnAt");
    private static final String ACCT = "ACCT#";
    private static final String REVOKE_PENDING = "REVOKE_PENDING#";

    private final DynamoDbClient client;
    private final String identityTable;
    private final String statusTable;
    private final int scanPageLimit;

    public DynamoIdentityTransferTarget(DynamoDbClient client, String identityTable, String statusTable) {
        this(client, identityTable, statusTable, 0);
    }

    /** 스캔 한 번에 읽을 최대 항목 수를 바꾼다. 0이면 기본 페이지 크기다. 시험에서 여러 페이지를 강제할 때만 쓴다. */
    DynamoIdentityTransferTarget(DynamoDbClient client, String identityTable, String statusTable, int scanPageLimit) {
        this.client = Objects.requireNonNull(client, "client");
        this.identityTable = requireName(identityTable);
        this.statusTable = requireName(statusTable);
        if (scanPageLimit < 0) {
            throw new IllegalArgumentException("scanPageLimit must not be negative");
        }
        this.scanPageLimit = scanPageLimit;
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("table name must not be blank");
        }
        return name;
    }

    @Override
    public Optional<MigratedItem> get(Table table, String pk, String sk) {
        if (table == Table.ACCOUNT_STATUS) {
            return getItem(statusTable, Map.of("accountId", s(pk)), Table.ACCOUNT_STATUS, pk, null);
        }
        return getItem(identityTable, Map.of("pk", s(pk), "sk", s(sk)), Table.IDENTITY, pk, sk);
    }

    private Optional<MigratedItem> getItem(String tableName, Map<String, AttributeValue> key, Table table, String pk, String sk) {
        var response = client.getItem(GetItemRequest.builder().tableName(tableName).key(key).consistentRead(true).build());
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toItem(table, pk, sk, response.item()));
    }

    @Override
    public void writeAllIfAbsent(List<MigratedItem> items) {
        Objects.requireNonNull(items, "items");
        if (items.isEmpty()) {
            return;
        }
        if (items.size() > MAX_TRANSACT_ITEMS) {
            throw new TransferException("묶음이 트랜잭션 상한을 넘어 쓰지 않는다");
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
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build());
        } catch (TransactionCanceledException e) {
            // 키가 이미 있거나 다른 조건이 어긋났다. 앞선 시도가 써 두었을 수도 있으므로 자동으로 다시 쓰지 않는다.
            throw new TransferException("쓰기 조건이 어긋나 쓰지 않았다. 재실행하면 다시 비교한다");
        } catch (SdkException e) {
            throw new TransferException("쓰기 결과를 확인하지 못했다(" + e.getClass().getSimpleName() + "). 자동으로 다시 쓰지 않는다");
        }
    }

    @Override
    public List<MigratedItem> queryAccountItems(String accountId) {
        List<MigratedItem> out = new ArrayList<>();
        get(Table.ACCOUNT_STATUS, accountId, null).ifPresent(out::add);
        Map<String, AttributeValue> values = Map.of(
                ":acct", s(ACCT + accountId),
                ":id", s(accountId),
                ":pend", s(REVOKE_PENDING + accountId));
        for (Map<String, AttributeValue> row : scanAll(identityTable,
                "begins_with(#pk, :acct) OR #acc = :id OR begins_with(#pk, :pend) OR begins_with(#sk, :pend)",
                Map.of("#pk", "pk", "#sk", "sk", "#acc", "accountId"), values)) {
            out.add(toItem(Table.IDENTITY, row.get("pk").s(), row.get("sk").s(), row));
        }
        return out;
    }

    @Override
    public Set<String> listAccountIds() {
        Set<String> ids = new HashSet<>();
        for (Map<String, AttributeValue> row : scanAll(statusTable, null, null, null)) {
            ids.add(row.get("accountId").s());
        }
        for (Map<String, AttributeValue> row : scanAll(identityTable, null, null, null)) {
            String pk = row.get("pk").s();
            if (pk.startsWith(ACCT)) {
                ids.add(pk.substring(ACCT.length()));
            }
        }
        return ids;
    }

    @Override
    public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
        Objects.requireNonNull(expected, "expected");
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
            } else {
                table = identityTable;
                key.put("pk", s(item.pk()));
                key.put("sk", s(item.sk()));
                names.put("#k", "pk");
            }
            conds.add("attribute_exists(#k)");
            int i = 0;
            for (Map.Entry<String, Object> attr : item.attributes().entrySet()) {
                names.put("#a" + i, attr.getKey());
                vals.put(":v" + i, av(attr.getValue()));
                conds.add("#a" + i + " = :v" + i);
                i++;
            }
            if (item.table() == Table.ACCOUNT_STATUS) {
                int j = 0;
                for (String name : REVOCATION_ATTRIBUTES) {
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
            client.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(actions).build());
        } catch (TransactionCanceledException e) {
            // 조건이 어긋났다. 값이 바뀌었거나, 앞선 시도가 이미 지운 뒤 응답을 잃었을 수 있다. 그룹을 다시 읽어 구분한다.
            if (queryAccountItems(accountId).isEmpty()) {
                throw new TransferException("삭제 결과를 확인하지 못했다. 재실행하면 이미 없음으로 센다");
            }
            return false;
        } catch (SdkException e) {
            throw new TransferException("삭제 결과를 확인하지 못했다(" + e.getClass().getSimpleName() + "). 자동으로 다시 지우지 않는다");
        }
        return true;
    }

    private List<Map<String, AttributeValue>> scanAll(String table, String filter, Map<String, String> names,
                                                      Map<String, AttributeValue> values) {
        List<Map<String, AttributeValue>> rows = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder scan = ScanRequest.builder().tableName(table).consistentRead(true);
            if (scanPageLimit > 0) {
                scan.limit(scanPageLimit);
            }
            if (filter != null) {
                scan.filterExpression(filter).expressionAttributeNames(names).expressionAttributeValues(values);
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
        throw new TransferException("지원하지 않는 속성 타입");
    }
}
