package com.ranikunlabs.platform.foundation.outbox;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Outbox 실행기. 임대(claim)로 가져온 건을 발행 포트로 내보내고, 결과를 릴레이 포트의 완료·실패 기록으로 남긴다.
 * 포트 계약은 바꾸지 않는다. {@link OutboxRelayPort#claimDue}, {@link OutboxRelayPort#markPublished},
 * {@link OutboxRelayPort#markFailed}만 쓴다.
 *
 * <h2>시간 기한</h2>
 * <ul>
 *   <li>호출 기한({@code callDeadline}): 호출 시작 뒤 이 시간이 지나면 새 발행을 시작하지 않는다.</li>
 *   <li>임대 여유({@code leaseMargin}): 임대 만료까지 남은 시간이 이보다 짧은 건은 새로 발행하지 않는다.
 *       발행 도중 임대가 끝나면 다른 릴레이가 같은 건을 다시 집어 중복 발행이 생기기 때문이다.</li>
 *   <li>남긴 건의 처리: 발행을 시작하지 않은 건은 완료도 실패도 기록하지 않는다. 임대는 만료까지 유지되고,
 *       만료 뒤 다음 claim이 다시 집는다. 이때 시도 횟수({@code attempt})는 이미 1 올랐다(claim에서 세었다).
 *       그래서 반복해서 남기면 시도 한도에 닿아 DEAD가 될 수 있다.</li>
 * </ul>
 * 시계({@code clock})는 주입한다. 이 클래스는 시스템 시계를 직접 읽지 않는다.
 *
 * <h2>결과 구분</h2>
 * <ul>
 *   <li>발행 성공 후 완료 기록 실패({@code publishedRecordFailed}): 발행은 나갔고 기록이 없다. 임대가 만료되면 같은 이벤트가 다시 발행된다.</li>
 *   <li>임대 상실({@code leaseLost}): 세대(fence)가 맞지 않아 기록이 버려졌다. 다른 릴레이가 인수했다. 발행 성공 뒤 상실이면 중복 발행 가능성이 있다.</li>
 *   <li>영구 실패({@code permanentFailed}): 포트에 DEAD로 바로 보내는 방법이 없다. 재시도 대기로 기록하고, 시도 한도에서 DEAD가 된다.
 *       {@code permanentFailed}는 {@code retried}·{@code dead}의 부분 집합이다.</li>
 * </ul>
 * 한 건의 실패가 나머지 건을 막지 않는다. 포트가 던진 기록 오류도 그 건에서만 센다.
 *
 * <p>이벤트 본문은 로그나 예외 메시지에 넣지 않는다. 발행 예외는 클래스 이름만 실패 사유로 남긴다.
 */
public final class OutboxRelayRunner {

    /** 한 번의 실행 결과 요약. 이벤트 본문은 없다. */
    public record RunSummary(
            int claimed,
            int published,
            int retried,
            int permanentFailed,
            int dead,
            int leaseLost,
            int publishedRecordFailed,
            int failureRecordFailed,
            int deferredByDeadline,
            int deferredByLeaseMargin) {
    }

    private final OutboxRelayPort port;
    private final OutboxPublisher publisher;
    private final Supplier<Instant> clock;
    private final Duration callDeadline;
    private final Duration leaseMargin;

    /**
     * @param callDeadline 호출 시작부터 새 발행을 멈추는 기한. 양수여야 한다.
     * @param leaseMargin 임대 만료까지 이보다 짧게 남은 건은 발행하지 않는다. 0 이상이어야 한다.
     */
    public OutboxRelayRunner(OutboxRelayPort port, OutboxPublisher publisher, Supplier<Instant> clock,
                             Duration callDeadline, Duration leaseMargin) {
        this.port = Objects.requireNonNull(port, "port");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.clock = Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(callDeadline, "callDeadline");
        Objects.requireNonNull(leaseMargin, "leaseMargin");
        if (callDeadline.isZero() || callDeadline.isNegative()) {
            throw new IllegalArgumentException("callDeadline must be positive (no hidden default)");
        }
        if (leaseMargin.isNegative()) {
            throw new IllegalArgumentException("leaseMargin must not be negative");
        }
        this.callDeadline = callDeadline;
        this.leaseMargin = leaseMargin;
    }

    /** 최대 {@code limit}건을 임대해 발행하고 결과를 기록한다. 임대할 건이 없으면 전부 0인 요약을 돌려준다. */
    public RunSummary runOnce(int limit, String relayId) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        Objects.requireNonNull(relayId, "relayId");
        Instant start = clock.get();
        Instant deadline = start.plus(callDeadline);
        List<ClaimedEvent> claimed = port.claimDue(start, limit, relayId);
        Tally tally = new Tally(claimed.size());
        for (ClaimedEvent event : claimed) {
            Instant now = clock.get();
            if (!now.isBefore(deadline)) {
                tally.deferredByDeadline++;
                continue;
            }
            if (!event.leaseUntil().isAfter(now.plus(leaseMargin))) {
                tally.deferredByLeaseMargin++;
                continue;
            }
            handle(event, tally);
        }
        return tally.summary();
    }

    private void handle(ClaimedEvent claimed, Tally tally) {
        OutboxPublisher.PublishOutcome outcome;
        try {
            outcome = publisher.publish(claimed.event());
        } catch (RuntimeException failure) {
            outcome = new OutboxPublisher.RetryableFailure(failure.getClass().getSimpleName());
        }
        if (outcome instanceof OutboxPublisher.Published) {
            tally.published++;
            try {
                if (!port.markPublished(claimed, clock.get())) {
                    tally.leaseLost++;
                }
            } catch (RuntimeException recordFailure) {
                tally.publishedRecordFailed++;
            }
            return;
        }
        String reason;
        boolean permanent;
        if (outcome instanceof OutboxPublisher.PermanentFailure permanentFailure) {
            reason = permanentFailure.reason();
            permanent = true;
        } else if (outcome instanceof OutboxPublisher.RetryableFailure retryable) {
            reason = retryable.reason();
            permanent = false;
        } else {
            reason = "NullOutcome";
            permanent = false;
        }
        try {
            FailureOutcome result = port.markFailed(claimed, clock.get(), reason == null ? "" : reason);
            if (result instanceof FailureOutcome.Dead) {
                tally.dead++;
            } else if (result instanceof FailureOutcome.LostLease) {
                tally.leaseLost++;
            } else {
                tally.retried++;
                if (permanent) {
                    tally.permanentFailed++;
                }
            }
        } catch (RuntimeException recordFailure) {
            tally.failureRecordFailed++;
        }
    }

    /** 실행 중 집계. 호출자에게는 {@link RunSummary}로만 돌려준다. */
    private static final class Tally {
        final int claimed;
        int published;
        int retried;
        int permanentFailed;
        int dead;
        int leaseLost;
        int publishedRecordFailed;
        int failureRecordFailed;
        int deferredByDeadline;
        int deferredByLeaseMargin;

        Tally(int claimed) {
            this.claimed = claimed;
        }

        RunSummary summary() {
            return new RunSummary(claimed, published, retried, permanentFailed, dead, leaseLost,
                    publishedRecordFailed, failureRecordFailed, deferredByDeadline, deferredByLeaseMargin);
        }
    }
}
