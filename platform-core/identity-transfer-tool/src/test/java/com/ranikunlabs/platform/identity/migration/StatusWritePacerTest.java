package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 속도 예약 규칙. 가짜 시계와 가짜 대기만 쓴다. 실제로 자지 않는다. */
class StatusWritePacerTest {

    private static final long GAP = 125_000_000L;

    /** 대기하면 시계가 그만큼 간다. 대기 길이를 기록한다. */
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

    private static StatusWritePacer pacer(FakeClock clock) {
        return new StatusWritePacer(clock, clock, GAP);
    }

    @Test
    void singleActionsAreSpacedEvenlyFromTheStart() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        for (int i = 0; i < 4; i++) {
            pacer.reserve(1);
        }
        // 첫 동작은 바로 나가고, 나머지는 125 ms 간격이다. 몰아 보내지 않는다.
        assertEquals(List.of(GAP, GAP, GAP), clock.waits);
    }

    @Test
    void eightAccountsFitInOneSecondAndTheNinthWaitsForTheSecond() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        for (int i = 0; i < 9; i++) {
            pacer.reserve(1);
        }
        // 9번째 시작은 1초 지점이다. 2 WCU × 9 / 1초 > 16이 되지 않는다.
        assertEquals(1_000_000_000L, clock.now);
    }

    @Test
    void multiActionReservationOccupiesItsWholeSlot() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        pacer.reserve(2);
        pacer.reserve(1);
        assertEquals(List.of(2 * GAP), clock.waits);
    }

    @Test
    void idleTimeDoesNotBankCredit() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        pacer.reserve(1);
        clock.now += 10_000_000_000L;
        pacer.reserve(1);
        pacer.reserve(1);
        // 쉰 시간을 모아 두었다가 한꺼번에 쓰지 않는다. 뒤의 동작만 간격을 기다린다.
        assertEquals(List.of(GAP), clock.waits);
    }

    @Test
    void zeroActionsNeverWait() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        pacer.reserve(0);
        pacer.reserve(0);
        assertTrue(clock.waits.isEmpty());
    }

    @Test
    void interruptBeforeWaitRejectsWithoutPausing() {
        FakeClock clock = new FakeClock();
        StatusWritePacer pacer = pacer(clock);
        pacer.reserve(1);
        Thread.currentThread().interrupt();
        try {
            assertThrows(TransferException.class, () -> pacer.reserve(1));
            assertTrue(clock.waits.isEmpty(), "interrupted before the wait must not pause");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptDuringWaitRejectsAndKeepsTheFlag() {
        StatusWritePacer.Clock clock = () -> 0L;
        StatusWritePacer.Pause interrupted = nanos -> {
            throw new InterruptedException("test");
        };
        StatusWritePacer pacer = new StatusWritePacer(clock, interrupted, GAP);
        pacer.reserve(1);
        try {
            assertThrows(TransferException.class, () -> pacer.reserve(1));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void unpacedNeverWaitsOrRejects() {
        StatusWritePacer pacer = StatusWritePacer.unpaced();
        pacer.reserve(100);
        pacer.reserve(100);
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void rejectsNegativeInterval() {
        FakeClock clock = new FakeClock();
        assertThrows(IllegalArgumentException.class, () -> new StatusWritePacer(clock, clock, -1L));
    }
}
