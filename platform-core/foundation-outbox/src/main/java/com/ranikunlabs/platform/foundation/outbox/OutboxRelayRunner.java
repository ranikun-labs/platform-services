package com.ranikunlabs.platform.foundation.outbox;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Outbox 실행기. 건을 한 건씩 임대(claim)해 발행 포트로 내보내고, 건마다 결과를 완료·실패 기록으로 남긴다.
 * 포트 계약은 바꾸지 않는다. {@link OutboxRelayPort#claimDue}, {@link OutboxRelayPort#markPublished},
 * {@link OutboxRelayPort#markFailed}만 쓴다.
 *
 * <h2>한 건씩 임대하는 이유</h2>
 * <p>여러 건을 한꺼번에 임대하고 순서대로 발행하면, 발행하지 않은 뒤쪽 건의 임대가 만료되고 claim마다 시도 횟수({@code attempt})가
 * 올라 정상 건이 DEAD가 된다. 그래서 발행 직전에 한 건만 임대한다. 색인 조회는 건당 한 번 늘어난다(비용).
 *
 * <h2>이 호출 안에서 같은 건을 다시 집지 않는다</h2>
 * <p>claim의 기준 시각은 발행 직전 시계 1밀리초 전이다. 이 호출이 실패시킨 건의 다음 시도 시각은 호출 기한 시각으로 기록한다
 * (실패 시각 대신). 기한 이전에 하는 claim은 그 시각보다 앞서므로 재시도 대기가 0이어도 같은 호출에서 다시 집히지 않는다.
 * 대가: 재시도는 실패 시각 + 대기가 아니라 호출 기한 + 대기 이후에 집힌다. 재시도가 최대 호출 기한만큼 늦어진다.
 * 임대 시각은 발행 직전 시계 기준이므로 발행 시간이 길어도 임대가 실제보다 일찍 끝나지 않는다.
 *
 * <h2>시간 기한과 여유</h2>
 * <ul>
 *   <li>호출 기한({@code callDeadline}): 임대 전에 확인한다. 기한 시각(시작 + 기한)에 닿거나 넘으면 새 임대를 하지 않는다.</li>
 *   <li>임대 여유({@code leaseMargin}): 새로 받은 임대의 남은 시간이 여유 이하이면 설정 오류다.
 *       {@link LeaseMarginConfigurationException}을 던진다. 이미 기록된 건은 그대로 두고, 방금 받은 한 건은 기록하지 않아
 *       임대 만료 뒤 다음 claim이 다시 집는다. 예외에는 그때까지의 요약이 담긴다.</li>
 *   <li>발행기 시간 초과는 {@code leaseMargin}보다 짧아야 한다. 발행이 임대 만료를 넘기면 다른 릴레이가 같은 건을 다시 집어
 *       중복 발행이 생긴다.</li>
 * </ul>
 *
 * <h2>예외와 중단</h2>
 * <ul>
 *   <li>발행기의 {@link Exception}(검사 예외 포함)은 그 건의 일시 실패다. 실패 기록을 남기고 다음 건으로 간다.</li>
 *   <li>발행기의 {@link Error}는 그 건에 실패 기록을 시도한 뒤 원래 {@code Error}를 다시 던진다. 기록 실패는 suppressed로 붙인다.
 *       남은 건은 임대하지 않는다.</li>
 *   <li>{@link InterruptedException}(또는 인터럽트 상태)이면 인터럽트 상태를 복원하고 새 건을 임대하지 않는다.</li>
 *   <li>{@link OutboxRelayPort#claimDue}의 예외는 잡지 않고 그대로 전파한다.</li>
 *   <li>한 건의 실패 기록이 실패해도 그 건만 센다({@code failureRecordFailed}). 다음 건은 계속한다.</li>
 * </ul>
 *
 * <h2>결과 구분</h2>
 * <ul>
 *   <li>{@code leaseLostAfterPublish}: 발행은 나갔는데 완료 기록의 세대(fence)가 맞지 않았다. 다른 릴레이가 인수했다. 중복 발행 가능성이 있다.</li>
 *   <li>{@code publishedRecordFailed}: 발행은 나갔는데 완료 기록이 예외로 실패했다. 임대가 만료되면 다시 발행된다.</li>
 *   <li>{@code leaseLostAfterFailure}: 실패 기록의 세대가 맞지 않아 기록이 버려졌다.</li>
 *   <li>{@code permanentFailed}: 발행기가 영구 실패를 돌려준 건 수. 재시도·DEAD와 무관하게 센다. 포트에 DEAD로 바로 보내는 방법이 없어
 *       영구 실패도 재시도 대기로 기록하고, 시도 한도에 닿으면 DEAD가 된다.</li>
 * </ul>
 *
 * <p>시계({@code clock})는 주입한다. 시계가 역행하면 기한·여유 판정이 틀어질 수 있다. 호출 안에서 시계가 뒤로 가면
 * 기한 판정이 늦게 참이 되고, 여유 판정이 과대평가될 수 있다. 운영 시계는 단조 증가해야 한다.
 *
 * <p>이벤트 본문은 로그나 예외 메시지에 넣지 않는다. 발행 예외의 사유는 클래스 이름이다(단순 이름이 없으면 전체 이름).
 */
public final class OutboxRelayRunner {

    /**
     * 한 번의 실행 결과 요약. 이벤트 본문은 없다.
     *
     * @param deadlineReached 호출 기한에 닿아 새 임대를 멈췄는가
     * @param emptyClaimLimitReached 조회 상한에 걸린 빈 claim이 {@link #MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN}회에 닿아 멈췄는가.
     *                               true면 색인을 끝까지 읽지 못했으므로 "할 일 없음"이 아니다
     */
    public record RunSummary(
            int claimed,
            int published,
            int retried,
            int permanentFailed,
            int dead,
            int leaseLostAfterPublish,
            int leaseLostAfterFailure,
            int publishedRecordFailed,
            int failureRecordFailed,
            boolean deadlineReached,
            boolean emptyClaimLimitReached) {

        /**
         * 조회 한도를 다 쓰고도 한 건도 내보내지 못했는가. 막힌 항목 뒤에 정상 건이 남아 있을 수 있으므로 운영자가 봐야 한다.
         * 빈 큐·정상 발행·기한 종료에서는 false다. 기한 종료는 {@code deadlineReached}로 따로 본다.
         */
        public boolean stalled() {
            return emptyClaimLimitReached && published == 0;
        }
    }

    /** 새로 받은 임대의 여유가 부족한 설정 오류. 이미 기록된 건은 그대로 두고, 그때까지의 요약을 담는다. */
    public static final class LeaseMarginConfigurationException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient RunSummary partialSummary;

        LeaseMarginConfigurationException(String message, RunSummary partialSummary) {
            super(message);
            this.partialSummary = partialSummary;
        }

        public RunSummary partialSummary() {
            return partialSummary;
        }
    }

    private final OutboxRelayPort port;
    private final OutboxPublisher publisher;
    private final Supplier<Instant> clock;
    private final Duration callDeadline;
    private final Duration leaseMargin;

    /**
     * @param callDeadline 호출 시작부터 새 임대를 멈추는 기한. 양수여야 한다.
     * @param leaseMargin 새 임대의 남은 시간이 이 값 이하이면 설정 오류다. 0 이상이어야 한다. 임대 시간과 같거나 길면 항상 실패한다.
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

    /**
     * 한 실행이 허용하는 "빈 결과 + 상한 도달" claim 호출의 수. 빈 결과가 상한 때문이면 다음 호출이 재개 위치에서
     * 이어 읽도록 계속 부른다. 임대에 성공한 호출은 세지 않는다(임대 수 {@code limit}이 따로 막는다).
     * 종료 증명: 루프의 매 반복은 (a) 임대 1건을 늘리거나 (b) 이 값을 1 늘리거나 (c) 빈 결과로 끝낸다.
     * 따라서 반복 수는 limit + 이 값을 넘지 않는다. 실행당 최대 조회 페이지 = (limit + 이 값) × 어댑터 페이지 상한 이하다.
     */
    public static final int MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN = 64;

    /**
     * 최대 {@code limit}건을 한 건씩 임대해 발행하고 건마다 결과를 기록한다.
     * 임대할 건이 없으면 전부 0인 요약을 돌려준다. 건수가 전부 0이어도 {@link RunSummary#stalled()}가 true면 할 일이 없는 것이 아니다.
     *
     * @throws LeaseMarginConfigurationException 새 임대의 여유가 부족할 때
     */
    public RunSummary runOnce(int limit, String relayId) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        Objects.requireNonNull(relayId, "relayId");
        Instant deadline = clock.get().plus(callDeadline);
        Tally tally = new Tally();
        int emptyCappedCalls = 0;
        while (tally.claimed < limit && emptyCappedCalls < MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN) {
            Instant now = clock.get();
            if (!now.isBefore(deadline)) {
                tally.deadlineReached = true;
                break;
            }
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            OutboxRelayPort.ClaimBatch result = port.claimBatch(now.minusMillis(1), 1, relayId);
            if (result.claimed().isEmpty()) {
                if (!result.pageLimitReached()) {
                    // 색인을 끝까지 읽고도 비었다. 지금 임대할 건이 없다.
                    break;
                }
                // 상한 때문에 비었다. 어댑터가 재개 위치를 가지고 있으므로 다음 호출이 뒤쪽을 이어 읽는다.
                emptyCappedCalls++;
                continue;
            }
            ClaimedEvent claimed = result.claimed().get(0);
            tally.claimed++;
            Instant afterClaim = clock.get();
            if (!claimed.leaseUntil().isAfter(afterClaim.plus(leaseMargin))) {
                throw new LeaseMarginConfigurationException(
                        "lease margin leaves no room to publish: leaseMargin must be shorter than the lease duration",
                        tally.summary());
            }
            if (!handle(claimed, deadline, tally)) {
                break;
            }
        }
        // 위의 break는 모두 이 값이 한도보다 작을 때만 일어난다. 따라서 기한 종료·빈 큐·인터럽트와 겹치지 않는다.
        tally.emptyClaimLimitReached = emptyCappedCalls >= MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN;
        return tally.summary();
    }

    /** 한 건을 발행하고 기록한다. 계속해도 되면 true. 인터럽트면 기록 뒤에 상태를 복원하고 false. */
    private boolean handle(ClaimedEvent claimed, Instant deadline, Tally tally) {
        OutboxPublisher.PublishOutcome outcome;
        boolean interrupted = false;
        try {
            outcome = publisher.publish(claimed.event());
        } catch (Error error) {
            recordFailureBeforeRethrow(claimed, deadline, error);
            throw error;
        } catch (Exception failure) {
            interrupted = failure instanceof InterruptedException;
            outcome = new OutboxPublisher.RetryableFailure(reasonOf(failure));
        }
        if (outcome == null) {
            outcome = new OutboxPublisher.RetryableFailure("NullOutcome");
        }
        if (outcome instanceof OutboxPublisher.Published) {
            tally.published++;
            try {
                if (!port.markPublished(claimed, clock.get())) {
                    tally.leaseLostAfterPublish++;
                }
            } catch (RuntimeException recordFailure) {
                tally.publishedRecordFailed++;
            }
        } else {
            String reason;
            if (outcome instanceof OutboxPublisher.PermanentFailure permanentFailure) {
                tally.permanentFailed++;
                reason = permanentFailure.reason();
            } else if (outcome instanceof OutboxPublisher.RetryableFailure retryable) {
                reason = retryable.reason();
            } else {
                reason = "UnknownOutcome";
            }
            try {
                FailureOutcome result = port.markFailed(claimed, failureAt(deadline), reason == null ? "" : reason);
                if (result instanceof FailureOutcome.Dead) {
                    tally.dead++;
                } else if (result instanceof FailureOutcome.LostLease) {
                    tally.leaseLostAfterFailure++;
                } else {
                    tally.retried++;
                }
            } catch (RuntimeException recordFailure) {
                tally.failureRecordFailed++;
            }
        }
        // 인터럽트 상태는 기록이 끝난 뒤에 복원한다. 복원된 상태에서 기록을 시도하면 저장소 호출이 막힐 수 있다.
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return !interrupted && !Thread.currentThread().isInterrupted();
    }

    /**
     * 실패 기록의 시각. 호출 기한보다 늦게 끝났으면 현재 시각, 아니면 기한 시각이다.
     * 같은 호출의 claim은 기한 이전에만 일어나므로, 이 시각 이후로 기록된 재시도 대기는 이 호출에서 다시 집히지 않는다.
     * 현재 시각을 쓰면 기한을 넘긴 발행 뒤의 대기 시간이 과거 시각이 되는 문제를 막는다.
     */
    private Instant failureAt(Instant deadline) {
        Instant now = clock.get();
        return now.isAfter(deadline) ? now : deadline;
    }

    /** 발행기가 Error를 던졌다. 그 건에 실패를 기록하고 원래 Error를 살린다. 기록 실패는 suppressed로 붙인다. */
    private void recordFailureBeforeRethrow(ClaimedEvent claimed, Instant deadline, Error error) {
        try {
            port.markFailed(claimed, failureAt(deadline), reasonOf(error));
        } catch (RuntimeException recordFailure) {
            error.addSuppressed(recordFailure);
        }
    }

    /** 실패 사유: 클래스의 단순 이름, 없으면 전체 이름. 메시지와 본문은 넣지 않는다. */
    static String reasonOf(Throwable failure) {
        String simple = failure.getClass().getSimpleName();
        return simple.isEmpty() ? failure.getClass().getName() : simple;
    }

    /** 실행 중 집계. 호출자에게는 {@link RunSummary}로만 돌려준다. */
    private static final class Tally {
        int claimed;
        int published;
        int retried;
        int permanentFailed;
        int dead;
        int leaseLostAfterPublish;
        int leaseLostAfterFailure;
        int publishedRecordFailed;
        int failureRecordFailed;
        boolean deadlineReached;
        boolean emptyClaimLimitReached;

        RunSummary summary() {
            return new RunSummary(claimed, published, retried, permanentFailed, dead, leaseLostAfterPublish,
                    leaseLostAfterFailure, publishedRecordFailed, failureRecordFailed, deadlineReached,
                    emptyClaimLimitReached);
        }
    }
}
