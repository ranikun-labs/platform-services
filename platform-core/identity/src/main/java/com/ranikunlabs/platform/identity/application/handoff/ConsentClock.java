package com.ranikunlabs.platform.identity.application.handoff;

import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 동의 확정에 쓰는 서버 시각의 이상을 감지한다(계약 §10.2 (k), G2 (2-a)·(3-a), DEC-150).
 *
 * <p>벽시계가 이전 관측값보다 뒤로 가거나, 한 요청 안에서 벽시계 경과와 monotonic 경과의 차이가 O-2(10초)를 넘거나,
 * 시계를 읽지 못하면 거부한다. 상태를 읽기 시작한 때부터 5초가 지난 요청도 거부한다(§5.5).
 * 시계 동기화나 절대 시각의 정확성을 증명하지 않으며, 요청 사이에 벽시계가 앞으로 간 것은 감지 대상이 아니다.
 *
 * <p>벽시계와 monotonic의 기준점은 요청마다 함께 새로 잡는다. 긴 유휴나 SnapStart 복원에서 두 시계가 다르게 흘러도
 * 요청 사이의 차이는 비교하지 않는다. 요청을 넘어 남기는 값은 관측한 가장 늦은 벽시계뿐이다.
 */
final class ConsentClock {

    private static final Logger LOG = LoggerFactory.getLogger(ConsentClock.class);

    /** O-2 = 10초. OAuth Lambda의 시계 판독과 같은 한계값이다. */
    static final long SKEW_LIMIT_MILLIS = 10_000L;

    /** 상태를 읽기 시작한 때(기준점)부터 동의 시각을 기록할 때까지의 상한(계약 §5.5). */
    static final long STATUS_READ_LIMIT_NANOS = 5_000_000_000L;

    private final Clock wall;
    private final LongSupplier monotonicNanos;
    private long latestWallMillis = Long.MIN_VALUE;

    ConsentClock(Clock wall, LongSupplier monotonicNanos) {
        this.wall = Objects.requireNonNull(wall);
        this.monotonicNanos = Objects.requireNonNull(monotonicNanos);
    }

    /** 요청의 기준점을 잡는다. 여기서 생긴 이상은 계정·로그인 확인 순서를 바꾸지 않도록 {@link Span}이 나중에 알린다. */
    Span begin() {
        try {
            return new Span(read(), null);
        } catch (ClockAnomaly anomaly) {
            return new Span(null, anomaly);
        }
    }

    final class Span {

        private final Reading start;
        private final ClockAnomaly startAnomaly;

        private Span(Reading start, ClockAnomaly startAnomaly) {
            this.start = start;
            this.startAnomaly = startAnomaly;
        }

        /** 기준점의 벽시계(epoch 초). */
        long startSeconds() {
            if (startAnomaly != null) {
                throw refused(startAnomaly);
            }
            return Math.floorDiv(start.wallMillis(), 1000L);
        }

        /** 시계를 다시 읽어 검사하고, 통과한 벽시계(epoch 초)를 돌려준다. */
        long check() {
            if (startAnomaly != null) {
                throw refused(startAnomaly);
            }
            try {
                Reading now = read();
                long wallElapsed = now.wallMillis() - start.wallMillis();
                long elapsedNanos = now.nanos() - start.nanos();
                long monotonicElapsed = elapsedNanos / 1_000_000L;
                if (Math.abs(wallElapsed - monotonicElapsed) > SKEW_LIMIT_MILLIS) {
                    throw new ClockAnomaly("clock_discontinuous");
                }
                if (elapsedNanos > STATUS_READ_LIMIT_NANOS) {
                    throw new ClockAnomaly("status_read_too_old");
                }
                return Math.floorDiv(now.wallMillis(), 1000L);
            } catch (ClockAnomaly anomaly) {
                throw refused(anomaly);
            }
        }
    }

    /** 읽기와 비교를 함께 잠근다. 동시에 온 요청의 읽기 순서가 뒤바뀌어 역행으로 보이지 않게 한다. */
    private synchronized Reading read() {
        long wallMillis;
        long nanos;
        try {
            wallMillis = wall.millis();
            nanos = monotonicNanos.getAsLong();
        } catch (RuntimeException unreadable) {
            throw new ClockAnomaly("clock_unreadable");
        }
        if (wallMillis < latestWallMillis) {
            throw new ClockAnomaly("clock_regressed");
        }
        latestWallMillis = wallMillis;
        return new Reading(wallMillis, nanos);
    }

    /** 이유만 고정 이벤트로 남긴다. 계정·요청·시각 값은 남기지 않는다. */
    private static HandoffFailureException refused(ClockAnomaly anomaly) {
        LOG.warn("dev ai request refused: reason={}", anomaly.getMessage());
        return new HandoffFailureException(Reason.CLOCK_UNRELIABLE);
    }

    private record Reading(long wallMillis, long nanos) {
    }

    private static final class ClockAnomaly extends RuntimeException {
        private ClockAnomaly(String fixedReason) {
            super(fixedReason, null, false, false);
        }
    }
}
