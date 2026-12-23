package com.ranikunlabs.platform.identity.application.devai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * 인증 코드 요청·확인(RPL-446)과 비밀번호 로그인 실패(RPL-627)의 응답 하한. 해당 분기를 같은 최소 시간 뒤에 돌려주어, 계정이 있는지에 따라 달라지는
 * 처리 시간(메일 발송, 추가 쓰기 등)으로 로그인 ID가 드러나지 않게 한다.
 *
 * <p>실제 처리 시간이 하한을 넘으면 그대로 돌려주고 초과 사실만 시간(밀리초)으로 남긴다. 하한을 넘는 차이는 여전히 드러날 수 있다
 * (런북의 알려진 한계와 DEV 측정 절차 참고). 시간 원천과 대기는 {@link Timing}으로 주입해 시험에서 실제로 기다리지 않는다.
 */
public final class ResponseTimeFloor {

    private static final Logger LOG = LoggerFactory.getLogger(ResponseTimeFloor.class);
    private static final long NANOS_PER_MILLI = 1_000_000L;

    /** 시간 원천과 대기. 운영은 {@link #system()}을, 시험은 가상 시계를 쓴다. */
    public interface Timing {

        long nanoTime();

        void sleepNanos(long nanos) throws InterruptedException;

        static Timing system() {
            return new Timing() {
                @Override
                public long nanoTime() {
                    return System.nanoTime();
                }

                @Override
                public void sleepNanos(long nanos) throws InterruptedException {
                    Thread.sleep(nanos / NANOS_PER_MILLI, (int) (nanos % NANOS_PER_MILLI));
                }
            };
        }
    }

    private final long minNanos;
    private final Timing timing;

    /** @param minMillis 최소 응답 시간(밀리초). 1 이상이어야 한다. 상한 검증은 설정 단계가 한다. */
    public ResponseTimeFloor(long minMillis, Timing timing) {
        if (minMillis < 1) {
            throw new IllegalArgumentException("minimum response millis must be positive");
        }
        this.minNanos = minMillis * NANOS_PER_MILLI;
        this.timing = Objects.requireNonNull(timing);
    }

    /** 처리 시작 시각. */
    public long begin() {
        return timing.nanoTime();
    }

    /** 처리 시작 시각부터 하한까지 남은 만큼 기다린 뒤 돌아간다. 이미 넘었으면 기다리지 않는다. */
    public void finish(long startNanos) {
        long elapsed = timing.nanoTime() - startNanos;
        long remaining = minNanos - elapsed;
        if (remaining <= 0) {
            LOG.info("response exceeded the minimum floor (elapsedMillis={})", elapsed / NANOS_PER_MILLI);
            return;
        }
        try {
            timing.sleepNanos(remaining);
        } catch (InterruptedException interrupted) {
            // 인터럽트로 일찍 돌아가면 하한이 깨진다. 상태만 복구하고 응답은 그대로 보낸다(드문 경우, 한계로 기록).
            Thread.currentThread().interrupt();
        }
    }
}
