package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;

import java.util.concurrent.TimeUnit;

/**
 * 상태 테이블 쓰기 속도 상한(RPL-565 write pace). 준비용 상태 테이블은 온디맨드 쓰기 상한이 20 WCU/s다. 트랜잭션 항목 하나는
 * 쓰기 단위 2개이므로 이 도구는 16 WCU/s 이하, 즉 8계정/s에 맞춘다. 동작 하나마다 125 ms 간격을 고정 시계열로 예약한다.
 *
 * <p>예약은 처음부터 고르게 간격을 둔다. 쌓아 두었다가 몰아 보내지 않는다. 대기 중 인터럽트가 오면 쓰기를 보내지 않고
 * {@link TransferException}으로 멈춘다. 잠금 해제는 호출자의 기존 경로를 따른다.
 *
 * <p>시계와 대기 함수는 주입한다. 시험은 가짜 시계로 돌리고 실제로 자지 않는다. {@link #unpaced()}는 간격이 0인 끈 상태이며
 * 시험 접점에서만 쓴다.
 */
public final class StatusWritePacer {

    /** 동작 하나의 간격. 2 WCU ÷ 16 WCU/s = 0.125 s. */
    public static final long INTERVAL_NANOS = 125_000_000L;

    /** 나노초 단위 단조 시계. */
    public interface Clock {
        long nanoTime();
    }

    /** 나노초만큼 대기한다. 인터럽트는 예외로 알린다. */
    public interface Pause {
        void pause(long nanos) throws InterruptedException;
    }

    private final Clock clock;
    private final Pause pause;
    private final long intervalNanos;
    /** 다음 동작을 시작할 수 있는 시각(나노초). 이 시각 이전의 예약은 없다. */
    private long nextFree;

    StatusWritePacer(Clock clock, Pause pause, long intervalNanos) {
        if (intervalNanos < 0) {
            throw new IllegalArgumentException("interval must not be negative");
        }
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.pause = java.util.Objects.requireNonNull(pause, "pause");
        this.intervalNanos = intervalNanos;
    }

    /** 실제 시계로 맞춘다. 운영 접점이 쓴다. */
    public static StatusWritePacer realTime() {
        return new StatusWritePacer(System::nanoTime, nanos -> TimeUnit.NANOSECONDS.sleep(nanos), INTERVAL_NANOS);
    }

    /** 간격 0, 대기 없음. 시험 접점에서만 쓴다. 속도 상한이 꺼진 상태다. */
    public static StatusWritePacer unpaced() {
        return new StatusWritePacer(System::nanoTime, nanos -> { }, 0L);
    }

    /**
     * 상태 테이블 동작 {@code actions}개를 쓰기 전에 호출한다. 시작 시각까지 기다린 뒤 돌아온다.
     * 0개면 아무것도 하지 않는다. 인터럽트가 왔으면 대기하지 않고 예외를 던진다(쓰기를 보내지 않는다).
     */
    public synchronized void reserve(int actions) {
        if (actions <= 0) {
            return;
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new TransferException("쓰기 속도 대기 중 중단 신호를 받아 쓰지 않았다");
        }
        long now = clock.nanoTime();
        long start = Math.max(now, nextFree);
        nextFree = start + actions * intervalNanos;
        long wait = start - now;
        if (wait > 0) {
            try {
                pause.pause(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransferException("쓰기 속도 대기 중 중단 신호를 받아 쓰지 않았다");
            }
        }
    }
}
