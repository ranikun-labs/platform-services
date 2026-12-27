package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 대상 포트를 감싸 상태 테이블 쓰기·삭제 호출 앞에 속도 예약을 넣는다(RPL-565 write pace). 읽기 메서드와 결과·예외는
 * 그대로 위임한다. 기본 메서드도 모두 위임 쪽으로 재정의해 우회 경로가 없게 한다.
 *
 * <p>동작 수는 상태 테이블 항목 수로 센다. 식별 테이블 항목은 세지 않는다. 예약은 실제 호출 직전에만 한다.
 */
final class PacedIdentityTransferTarget implements Target {

    private final Target delegate;
    private final StatusWritePacer pacer;

    PacedIdentityTransferTarget(Target delegate, StatusWritePacer pacer) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.pacer = Objects.requireNonNull(pacer, "pacer");
    }

    private static int statusActions(List<MigratedItem> items) {
        if (items == null) {
            // null은 위임 대상이 같은 예외로 거절한다. 여기서 다른 예외를 내지 않는다.
            return 0;
        }
        int n = 0;
        for (MigratedItem item : items) {
            if (item.table() == Table.ACCOUNT_STATUS) {
                n++;
            }
        }
        return n;
    }

    @Override
    public String targetIdentity() {
        return delegate.targetIdentity();
    }

    @Override
    public Optional<MigratedItem> get(Table table, String pk, String sk) {
        return delegate.get(table, pk, sk);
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
    public void writeAllIfAbsent(List<MigratedItem> items) {
        pacer.reserve(statusActions(items));
        delegate.writeAllIfAbsent(items);
    }

    @Override
    public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
        pacer.reserve(statusActions(items) + statusActions(copyChecks));
        delegate.writeAllIfAbsent(items, copyChecks);
    }

    @Override
    public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
        pacer.reserve(statusActions(expected));
        return delegate.deleteAccountGroupIfUnchanged(accountId, expected);
    }
}
