package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 감싸기 규칙: 예약은 상태 테이블 동작 수만큼, 결과와 예외는 그대로 위임. 가짜 시계만 쓴다. */
class PacedIdentityTransferTargetTest {

    private static final long GAP = 125_000_000L;

    static final class FakeClock implements StatusWritePacer.Clock, StatusWritePacer.Pause {
        long now;
        final List<Long> waits = new ArrayList<>();

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void pause(long nanos) {
            waits.add(nanos);
            now += nanos;
        }
    }

    /** 호출을 기록하는 대상. 예외를 던질 수 있다. 기본 메서드는 재정의하지 않는다(원본의 기본 동작 확인용). */
    static final class RecordingTarget implements Target {
        final List<String> calls = new ArrayList<>();
        RuntimeException toThrow;

        @Override
        public String targetIdentity() {
            calls.add("targetIdentity");
            return "id";
        }

        @Override
        public Optional<MigratedItem> get(Table table, String pk, String sk) {
            calls.add("get");
            return Optional.empty();
        }

        @Override
        public Map<String, List<MigratedItem>> scanAccountGroups() {
            calls.add("scanAccountGroups");
            return Map.of();
        }

        @Override
        public Set<String> listAccountIds() {
            calls.add("listAccountIds");
            return Set.of();
        }

        @Override
        public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
            calls.add("write2");
            if (toThrow != null) {
                throw toThrow;
            }
        }

        @Override
        public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
            calls.add("delete");
            if (toThrow != null) {
                throw toThrow;
            }
            return true;
        }
    }

    private static MigratedItem status(String account) {
        return new MigratedItem(Table.ACCOUNT_STATUS, account, null, Map.of("version", 1L));
    }

    private static MigratedItem identity(String account) {
        return new MigratedItem(Table.IDENTITY, "ACCT#" + account, "PROFILE", Map.of("name", "x"));
    }

    @Test
    void writesPaceByStatusActionsOnly() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));

        // 계정 하나: 상태 행 1 + 식별 항목 2. 상태 동작은 1개다.
        paced.writeAllIfAbsent(List.of(status("a"), identity("a"), identity("a")), List.of());
        paced.writeAllIfAbsent(List.of(status("b"), identity("b")), List.of());

        // 두 번째 쓰기는 125 ms 뒤에 나간다. 식별 항목은 간격을 만들지 않는다.
        assertEquals(List.of(GAP), clock.waits);
        assertEquals(List.of("write2", "write2"), inner.calls);
    }

    @Test
    void copyCheckCountsAsStatusAction() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));

        paced.writeAllIfAbsent(List.of(identity("a")), List.of(status("a")));
        paced.writeAllIfAbsent(List.of(identity("b")), List.of(status("b")));

        assertEquals(List.of(GAP), clock.waits);
    }

    @Test
    void deleteCountsExpectedStatusRow() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));

        assertTrue(paced.deleteAccountGroupIfUnchanged("a", List.of(status("a"), identity("a"))));
        assertTrue(paced.deleteAccountGroupIfUnchanged("b", List.of(status("b"), identity("b"))));
        assertEquals(List.of(GAP), clock.waits);
        assertEquals(List.of("delete", "delete"), inner.calls);
    }

    @Test
    void readsAreDelegatedWithoutPacing() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));

        paced.targetIdentity();
        paced.get(Table.ACCOUNT_STATUS, "a", null);
        paced.scanAccountGroups();
        paced.listAccountIds();
        assertTrue(clock.waits.isEmpty());
        assertEquals(List.of("targetIdentity", "get", "scanAccountGroups", "listAccountIds"), inner.calls);
    }

    @Test
    void delegateExceptionIsPassedThroughUnchanged() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        TransferException original = new TransferException("고정 문구");
        inner.toThrow = original;
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));

        TransferException thrown = assertThrows(TransferException.class,
                () -> paced.writeAllIfAbsent(List.of(status("a")), List.of()));
        assertSame(original, thrown);
    }

    @Test
    void interruptedPacerSendsNothing() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));
        paced.writeAllIfAbsent(List.of(status("a")), List.of());

        Thread.currentThread().interrupt();
        try {
            assertThrows(TransferException.class,
                    () -> paced.writeAllIfAbsent(List.of(status("b")), List.of()));
        } finally {
            Thread.interrupted();
        }
        // 중단된 쓰기는 대상에 도달하지 않는다.
        assertEquals(List.of("write2"), inner.calls);
    }

    @Test
    void nullItemsAreDelegatedAndRejectedByTheTarget() {
        FakeClock clock = new FakeClock();
        RecordingTarget inner = new RecordingTarget();
        Target paced = new PacedIdentityTransferTarget(inner, new StatusWritePacer(clock, clock, GAP));
        // 위임 대상이 null을 어떻게 거절하든 감싸기가 바꾸지 않는다. 여기서는 예외 없이 위임만 확인한다.
        paced.writeAllIfAbsent(null, List.of());
        assertEquals(List.of("write2"), inner.calls);
    }
}
