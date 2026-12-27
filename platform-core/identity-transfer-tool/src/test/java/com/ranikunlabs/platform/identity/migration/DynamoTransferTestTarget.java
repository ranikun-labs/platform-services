package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 시험용 감싸기(RPL-601). 조건식과 쓰기·삭제 로직은 운영 구현 {@link DynamoIdentityTransferTarget}을 그대로 쓴다.
 * 이 클래스는 클라이언트 앞에 끼운 훅으로 시험 장애(쓰기 실패, 삭제 직전 값 변경)를 넣고, 시험용 스냅샷을 읽을 뿐이다.
 * 실제 AWS에는 연결하지 않는다(DynamoDB Local 엔드포인트만 받는다).
 */
final class DynamoTransferTestTarget implements Target {
    @Override
    public String targetIdentity() {
        return identityTable + "|" + statusTable + "|" + client.serviceClientConfiguration().region();
    }


    private final DynamoDbClient client;
    private final String identityTable;
    private final String statusTable;
    private DynamoIdentityTransferTarget delegate;
    int writeCalls;
    int deleteCalls;
    /** n번째 쓰기 묶음(1부터)을 보내기 전에 실패시킨다. -1이면 실패하지 않는다. */
    int failWriteAt = -1;
    /** 되돌리기 삭제의 트랜잭션 직전에 호출된다(조건 검사 뒤, 실제 삭제 전). */
    Runnable beforeDeleteTransact = () -> { };

    DynamoTransferTestTarget(DynamoDbClient client, String identityTable, String statusTable) {
        this.client = Objects.requireNonNull(client, "client");
        this.identityTable = identityTable;
        this.statusTable = statusTable;
        this.delegate = build(0);
    }

    /** 스캔 한 번에 읽을 항목 수를 바꾼다(여러 페이지 강제). */
    void setScanLimit(int limit) {
        this.delegate = build(limit);
    }

    private DynamoIdentityTransferTarget build(int scanLimit) {
        return new DynamoIdentityTransferTarget(hooked(client), identityTable, statusTable, scanLimit);
    }

    /** 클라이언트 앞의 훅. 트랜잭션 요청이 나갈 때만 시험 장애를 넣는다. 나머지 호출은 그대로 넘긴다. */
    private DynamoDbClient hooked(DynamoDbClient real) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if ("transactWriteItems".equals(method.getName()) && args != null && args.length == 1
                            && args[0] instanceof TransactWriteItemsRequest request) {
                        onTransact(request);
                    }
                    try {
                        return method.invoke(real, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private void onTransact(TransactWriteItemsRequest request) {
        boolean deletes = request.transactItems().stream().anyMatch(a -> a.delete() != null);
        if (deletes) {
            deleteCalls++;
            beforeDeleteTransact.run();
            return;
        }
        writeCalls++;
        if (writeCalls == failWriteAt) {
            throw new IllegalStateException("injected write failure");
        }
    }

    @Override
    public Optional<MigratedItem> get(Table table, String pk, String sk) {
        return delegate.get(table, pk, sk);
    }

    @Override
    public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
        delegate.writeAllIfAbsent(items, copyChecks);
    }

    @Override
    public Map<String, List<MigratedItem>> scanAccountGroups() {
        return delegate.scanAccountGroups();
    }

    @Override
    public List<MigratedItem> scanAllItems() {
        return delegate.scanAllItems();
    }

    @Override
    public Set<String> listAccountIds() {
        return delegate.listAccountIds();
    }

    @Override
    public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
        return delegate.deleteAccountGroupIfUnchanged(accountId, expected);
    }

    String identityTableName() {
        return identityTable;
    }

    String statusTableName() {
        return statusTable;
    }

    /** 현재 테이블 전체 내용을 {@code table|pk|sk} 키로 묶는다(시험 비교용, 원시 클라이언트로 읽는다). */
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
            if (startKey != null) {
                scan.exclusiveStartKey(startKey);
            }
            var page = client.scan(scan.build());
            rows.addAll(page.items());
            startKey = page.hasLastEvaluatedKey() && !page.lastEvaluatedKey().isEmpty() ? page.lastEvaluatedKey() : null;
        } while (startKey != null);
        return rows;
    }

    private static MigratedItem toItem(Table table, String pk, String sk, Map<String, AttributeValue> row) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        for (Map.Entry<String, AttributeValue> e : row.entrySet()) {
            if (table == Table.IDENTITY && ("pk".equals(e.getKey()) || "sk".equals(e.getKey()))) {
                continue;
            }
            AttributeValue v = e.getValue();
            if (v.s() != null) {
                attrs.put(e.getKey(), v.s());
            } else if (v.n() != null) {
                attrs.put(e.getKey(), Long.parseLong(v.n()));
            } else if (v.bool() != null) {
                attrs.put(e.getKey(), v.bool());
            } else {
                throw new TransferException("시험 대상: 지원하지 않는 속성 타입");
            }
        }
        return new MigratedItem(table, pk, table == Table.ACCOUNT_STATUS ? null : sk, attrs);
    }
}
