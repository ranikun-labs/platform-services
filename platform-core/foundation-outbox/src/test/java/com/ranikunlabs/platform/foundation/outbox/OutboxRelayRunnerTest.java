package com.ranikunlabs.platform.foundation.outbox;

import com.ranikunlabs.platform.foundation.outbox.OutboxRelayRunner.LeaseMarginConfigurationException;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayRunner.RunSummary;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher.PermanentFailure;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher.Published;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher.PublishOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher.RetryableFailure;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Docker 없이 도는 실행기 시험. 인메모리 어댑터와 가짜 발행기를 쓴다. */
class OutboxRelayRunnerTest {

    private static final Instant T0 = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY = new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
    private static final Duration DEADLINE = Duration.ofMinutes(1);
    private static final Duration NO_MARGIN = Duration.ZERO;

    /** 발행 결과를 이벤트 id별로 정하는 가짜 발행기. 호출 순서를 남긴다. */
    private static final class ScriptedPublisher implements OutboxPublisher {
        final Function<OutboxEvent, PublishOutcome> script;
        final List<String> published = new ArrayList<>();

        ScriptedPublisher(Function<OutboxEvent, PublishOutcome> script) {
            this.script = script;
        }

        @Override
        public PublishOutcome publish(OutboxEvent event) {
            published.add(event.eventId());
            return script.apply(event);
        }
    }

    /** 릴레이 포트 위임자. 완료 기록이나 실패 기록을 실패시킬 수 있다. */
    private static final class FlakyPort implements OutboxRelayPort {
        final OutboxRelayPort delegate;
        boolean failMarkPublished;
        boolean failMarkFailed;

        FlakyPort(OutboxRelayPort delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<ClaimedEvent> claimDue(Instant now, int limit, String relayId) {
            return delegate.claimDue(now, limit, relayId);
        }

        @Override
        public boolean markPublished(ClaimedEvent claimed, Instant now) {
            if (failMarkPublished) {
                throw new IllegalStateException("simulated completion write failure");
            }
            return delegate.markPublished(claimed, now);
        }

        @Override
        public FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason) {
            if (failMarkFailed) {
                throw new IllegalStateException("simulated failure write failure");
            }
            return delegate.markFailed(claimed, now, reason);
        }

        @Override
        public DeadPage listDead(String cursor, int limit) {
            return delegate.listDead(cursor, limit);
        }

        @Override
        public boolean requeueDead(String eventId, long expectedFence, Instant now) {
            return delegate.requeueDead(eventId, expectedFence, now);
        }

        @Override
        public Optional<OutboxRecord> find(String eventId) {
            return delegate.find(eventId);
        }
    }

    private static OutboxEvent event(String id) {
        return new OutboxEvent(id, "notification.requested", "account-1", "{\"id\":\"" + id + "\"}", T0.minusSeconds(60));
    }

    /** 검사 예외를 예외 선언 없이 던진다(발행기가 InterruptedException을 던지는 경우 재현). */
    private static <T extends Throwable> void throwUnchecked(Throwable t) throws T {
        throw (T) t;
    }

    private static final class Harness {
        final InMemoryOutboxAdapter store;
        final AtomicReference<Instant> now = new AtomicReference<>(T0);
        final FlakyPort port;

        Harness(OutboxPolicy policy, String... ids) {
            this.store = new InMemoryOutboxAdapter(policy);
            this.port = new FlakyPort(store);
            for (String id : ids) {
                store.appendIdempotent(event(id));
            }
        }

        Harness(String... ids) {
            this(POLICY, ids);
        }

        OutboxRelayRunner runner(OutboxPublisher publisher, Duration deadline, Duration margin) {
            return new OutboxRelayRunner(port, publisher, now::get, deadline, margin);
        }

        OutboxRecord record(String id) {
            return store.find(id).orElseThrow();
        }
    }

    /** claimed, published, retried, permanentFailed, dead, leaseLostAfterPublish, leaseLostAfterFailure,
     *  publishedRecordFailed, failureRecordFailed, deadlineReached 순서. emptyClaimLimitReached는 항상 false다. */
    private static RunSummary summary(int claimed, int published, int retried, int permanent, int dead,
                                      int lostAfterPublish, int lostAfterFailure, int publishedRecordFailed,
                                      int failureRecordFailed, boolean deadlineReached) {
        return new RunSummary(claimed, published, retried, permanent, dead, lostAfterPublish, lostAfterFailure,
                publishedRecordFailed, failureRecordFailed, deadlineReached, false);
    }

    @Test
    void allSucceedingEventsArePublishedAndRecorded() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(3, 3, 0, 0, 0, 0, 0, 0, 0, false));
        assertThat(publisher.published).containsExactly("A", "B", "C");
        assertThat(h.record("A").status()).isEqualTo(OutboxStatus.PUBLISHED);
    }

    @Test
    void mixedFailuresAreRecordedPerEventWithoutBlockingTheRest() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> switch (e.eventId()) {
            case "B" -> new RetryableFailure("upstream busy");
            case "C" -> new PermanentFailure("bad shape");
            default -> new Published();
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(3, 1, 2, 1, 0, 0, 0, 0, 0, false));
        assertThat(h.record("B").lastError()).isEqualTo("upstream busy");
        assertThat(h.record("C").lastError()).isEqualTo("bad shape");
        assertThat(h.record("C").status()).isEqualTo(OutboxStatus.RETRY_WAIT);
    }

    @Test
    void aPermanentFailureIsCountedEvenWhenItBecomesDead() {
        OutboxPolicy oneTry = new OutboxPolicy(1, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
        Harness h = new Harness(oneTry, "A");

        RunSummary result = h.runner(new ScriptedPublisher(e -> new PermanentFailure("bad")), DEADLINE, NO_MARGIN)
                .runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 0, 0, 1, 1, 0, 0, 0, 0, false));
    }

    @Test
    void aPublisherExceptionIsRetryableAndNoBodyReachesTheRecordedReason() {
        Harness h = new Harness("A");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            throw new IllegalStateException("payload {\"secret\":\"do-not-leak\"}");
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 0, 1, 0, 0, 0, 0, 0, 0, false));
        String recorded = h.record("A").lastError();
        assertThat(recorded).isEqualTo("IllegalStateException");
        assertThat(recorded).doesNotContain("secret").doesNotContain("do-not-leak");
    }

    @Test
    void anAnonymousExceptionUsesItsFullClassNameAsTheReason() {
        Harness h = new Harness("A");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            throw new RuntimeException("x") {
            };
        });

        h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(h.record("A").lastError())
                .startsWith("com.ranikunlabs.platform.foundation.outbox.OutboxRelayRunnerTest$");
    }

    @Test
    void aCompletionRecordFailureAfterPublishingIsCountedSeparately() {
        Harness h = new Harness("A");
        h.port.failMarkPublished = true;

        RunSummary result = h.runner(new ScriptedPublisher(e -> new Published()), DEADLINE, NO_MARGIN)
                .runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 1, 0, 0, 0, 0, 0, 1, 0, false));
        // 완료 기록이 없으니 임대가 만료되면 다시 집힌다(중복 발행 가능성을 결과에 드러낸다).
        assertThat(h.record("A").status()).isEqualTo(OutboxStatus.LEASED);
    }

    @Test
    void aFailureRecordFailureDoesNotBlockTheNextEvent() {
        Harness h = new Harness("A", "B");
        h.port.failMarkFailed = true;
        ScriptedPublisher publisher = new ScriptedPublisher(e -> e.eventId().equals("A")
                ? new RetryableFailure("busy") : new Published());

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(2, 1, 0, 0, 0, 0, 0, 0, 1, false));
        assertThat(publisher.published).containsExactly("A", "B");
    }

    @Test
    void aLostLeaseAfterPublishingIsReportedAsLeaseLoss() {
        Harness h = new Harness("A");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            // 발행하는 사이 임대가 만료되고 다른 릴레이가 인수했다.
            h.now.set(T0.plusSeconds(31));
            h.store.claimDue(h.now.get(), 1, "relay-2");
            return new Published();
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 1, 0, 0, 0, 1, 0, 0, 0, false));
        assertThat(h.record("A").owner()).isEqualTo("relay-2");
    }

    @Test
    void anEventThatReachesTheAttemptLimitIsReportedAsDead() {
        OutboxPolicy oneTry = new OutboxPolicy(1, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
        Harness h = new Harness(oneTry, "A");

        RunSummary result = h.runner(new ScriptedPublisher(e -> new RetryableFailure("still down")), DEADLINE, NO_MARGIN)
                .runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 0, 0, 0, 1, 0, 0, 0, 0, false));
        assertThat(h.record("A").status()).isEqualTo(OutboxStatus.DEAD);
    }

    @Test
    void theCallDeadlineIsCheckedBeforeEachClaimAndAtTheExactBoundary() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            h.now.set(T0.plusSeconds(60)); // 기한 정각
            return new Published();
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 1, 0, 0, 0, 0, 0, 0, 0, true));
        assertThat(publisher.published).containsExactly("A");
        // 기한 뒤에 임대하지 않은 건은 임대 상태 없이 남는다(시도 횟수도 그대로다).
        assertThat(h.record("B").status()).isEqualTo(OutboxStatus.PENDING);
        assertThat(h.record("B").attempt()).isZero();
    }

    @Test
    void aFiftyEventSlowRunPublishesEveryEventOnItsFirstAttempt() {
        // 회귀(R1 M1): 한꺼번에 임대하면 뒤쪽 건이 임대 만료로 다시 집혀 DEAD가 된다. 한 건씩 임대하면 그렇지 않다.
        Harness h = new Harness();
        for (int i = 1; i <= 50; i++) {
            h.store.appendIdempotent(event("E" + i));
        }
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            h.now.set(h.now.get().plusSeconds(5)); // 건당 5초, 임대 30초
            return new Published();
        });

        RunSummary result = h.runner(publisher, Duration.ofHours(1), NO_MARGIN).runOnce(50, "relay-1");

        assertThat(result).isEqualTo(summary(50, 50, 0, 0, 0, 0, 0, 0, 0, false));
        for (int i = 1; i <= 50; i++) {
            assertThat(h.record("E" + i).attempt()).as("attempt of E%d", i).isEqualTo(1);
        }
    }

    @Test
    void aLeaseMarginThatLeavesNoRoomIsAConfigurationErrorWithThePartialSummary() {
        Harness h = new Harness("A", "B");
        // 임대 30초. 여유가 29.999초이면 새 임대의 남은 시간(29.999초)과 같아 설정 오류다(여유 정각).
        OutboxRelayRunner runner = h.runner(new ScriptedPublisher(e -> new Published()), DEADLINE,
                Duration.ofMillis(29_999));

        assertThatThrownBy(() -> runner.runOnce(10, "relay-1"))
                .isInstanceOf(LeaseMarginConfigurationException.class)
                .satisfies(error -> assertThat(((LeaseMarginConfigurationException) error).partialSummary())
                        .isEqualTo(summary(1, 0, 0, 0, 0, 0, 0, 0, 0, false)));
        // 방금 받은 A는 기록하지 않아 임대 만료 뒤 다시 집힌다. 아직 손대지 않은 B는 그대로다.
        assertThat(h.record("A").status()).isEqualTo(OutboxStatus.LEASED);
        assertThat(h.record("B").status()).isEqualTo(OutboxStatus.PENDING);
    }

    @Test
    void aLeaseMarginJustBelowTheRemainingTimeIsAccepted() {
        Harness h = new Harness("A");
        OutboxRelayRunner runner = h.runner(new ScriptedPublisher(e -> new Published()), DEADLINE,
                Duration.ofMillis(29_998));

        assertThat(runner.runOnce(10, "relay-1")).isEqualTo(summary(1, 1, 0, 0, 0, 0, 0, 0, 0, false));
    }

    @Test
    void aFirstEventErrorIsRecordedAndRethrownWithoutTouchingTheRest() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            throw new AssertionError("publisher bug");
        });
        OutboxRelayRunner runner = h.runner(publisher, DEADLINE, NO_MARGIN);

        assertThatThrownBy(() -> runner.runOnce(10, "relay-1")).isInstanceOf(AssertionError.class);
        assertThat(h.record("A").status()).isEqualTo(OutboxStatus.RETRY_WAIT);
        assertThat(h.record("A").attempt()).isEqualTo(1);
        assertThat(h.record("B").attempt()).isZero();
        assertThat(h.record("C").attempt()).isZero();
        assertThat(publisher.published).containsExactly("A");
    }

    @Test
    void aFailureRecordErrorDuringAnErrorIsAttachedAsSuppressed() {
        Harness h = new Harness("A");
        h.port.failMarkFailed = true;
        OutboxRelayRunner runner = h.runner(new ScriptedPublisher(e -> {
            throw new AssertionError("publisher bug");
        }), DEADLINE, NO_MARGIN);

        AssertionError thrown = null;
        try {
            runner.runOnce(10, "relay-1");
        } catch (AssertionError error) {
            thrown = error;
        }
        assertThat(thrown).isNotNull();
        assertThat(thrown.getSuppressed()).hasSize(1);
    }

    @Test
    void anInterruptedPublisherStopsTheRunAndRestoresTheFlag() {
        Harness h = new Harness("A", "B");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            throwUnchecked(new InterruptedException("stop"));
            return null;
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");
        try {
            assertThat(result).isEqualTo(summary(1, 0, 1, 0, 0, 0, 0, 0, 0, false));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(h.record("B").status()).isEqualTo(OutboxStatus.PENDING);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aRunThatStartsInterruptedClaimsNothing() {
        Harness h = new Harness("A");
        Thread.currentThread().interrupt();
        try {
            RunSummary result = h.runner(new ScriptedPublisher(e -> new Published()), DEADLINE, NO_MARGIN)
                    .runOnce(10, "relay-1");
            assertThat(result).isEqualTo(summary(0, 0, 0, 0, 0, 0, 0, 0, 0, false));
            assertThat(h.record("A").status()).isEqualTo(OutboxStatus.PENDING);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aFailedEventIsNotClaimedAgainInTheSameRunWithZeroBackoff() {
        // 재시도 대기 0 + 시계가 진행한다. 같은 호출 안에서 방금 실패한 건을 다시 집으면 안 된다.
        OutboxPolicy zeroBackoff = new OutboxPolicy(3, List.of(Duration.ZERO), Duration.ofSeconds(30));
        Harness h = new Harness(zeroBackoff, "A");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            h.now.set(h.now.get().plusSeconds(1));
            return new RetryableFailure("busy");
        });
        OutboxRelayRunner runner = h.runner(publisher, DEADLINE, NO_MARGIN);

        assertThat(runner.runOnce(10, "relay-1")).isEqualTo(summary(1, 0, 1, 0, 0, 0, 0, 0, 0, false));
        assertThat(h.record("A").attempt()).isEqualTo(1);

        // 다음 호출에서는 집힌다(시계가 진행했으므로).
        h.now.set(T0.plusSeconds(120));
        assertThat(runner.runOnce(10, "relay-1")).isEqualTo(summary(1, 0, 1, 0, 0, 0, 0, 0, 0, false));
        assertThat(h.record("A").attempt()).isEqualTo(2);
    }

    @Test
    void aFailedEventIsNotClaimedAgainInTheSameRunWithAShortBackoffAndAFrozenClock() {
        OutboxPolicy shortBackoff = new OutboxPolicy(3, List.of(Duration.ofMillis(1)), Duration.ofSeconds(30));
        Harness h = new Harness(shortBackoff, "A", "B");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new RetryableFailure("busy"));

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(2, 0, 2, 0, 0, 0, 0, 0, 0, false));
        assertThat(h.record("A").attempt()).isEqualTo(1);
        assertThat(h.record("B").attempt()).isEqualTo(1);
    }

    @Test
    void anEmptyClaimReturnsAZeroSummaryAndPublishesNothing() {
        Harness h = new Harness();
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        assertThat(h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1"))
                .isEqualTo(summary(0, 0, 0, 0, 0, 0, 0, 0, 0, false));
        assertThat(publisher.published).isEmpty();
    }

    @Test
    void theRunnerRejectsInvalidSettings() {
        Harness h = new Harness();
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        assertThatThrownBy(() -> new OutboxRelayRunner(h.port, publisher, h.now::get, Duration.ZERO, NO_MARGIN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxRelayRunner(h.port, publisher, h.now::get, DEADLINE, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(0, "relay-1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
