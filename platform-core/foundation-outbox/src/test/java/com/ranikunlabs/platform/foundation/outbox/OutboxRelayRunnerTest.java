package com.ranikunlabs.platform.foundation.outbox;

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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** Docker 없이 도는 실행기 시험. 인메모리 어댑터와 가짜 발행기를 쓴다. */
class OutboxRelayRunnerTest {

    private static final Instant T0 = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY = new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
    private static final Duration DEADLINE = Duration.ofMinutes(1);
    private static final Duration NO_MARGIN = Duration.ZERO;

    /** 발행 결과를 이벤트 id별로 정하는 가짜 발행기. 호출 기록을 남긴다. */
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

    /** 릴레이 포트 위임자. markPublished만 실패시킬 수 있다(완료 기록 실패 재현). */
    private static final class FlakyPort implements OutboxRelayPort {
        final OutboxRelayPort delegate;
        boolean failMarkPublished;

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
        public java.util.Optional<OutboxRecord> find(String eventId) {
            return delegate.find(eventId);
        }
    }

    private static OutboxEvent event(String id) {
        return new OutboxEvent(id, "notification.requested", "account-1", "{\"id\":\"" + id + "\"}", T0.minusSeconds(60));
    }

    private static final class Harness {
        final InMemoryOutboxAdapter store = new InMemoryOutboxAdapter(POLICY);
        final AtomicReference<Instant> now = new AtomicReference<>(T0);
        final FlakyPort port = new FlakyPort(store);

        Harness(String... ids) {
            for (String id : ids) {
                store.appendIdempotent(event(id));
            }
        }

        OutboxRelayRunner runner(ScriptedPublisher publisher, Duration deadline, Duration margin) {
            return new OutboxRelayRunner(port, publisher, now::get, deadline, margin);
        }
    }

    private static RunSummary summary(int claimed, int published, int retried, int permanent, int dead, int leaseLost,
                                      int publishedRecordFailed, int failureRecordFailed,
                                      int deferredByDeadline, int deferredByLeaseMargin) {
        return new RunSummary(claimed, published, retried, permanent, dead, leaseLost, publishedRecordFailed,
                failureRecordFailed, deferredByDeadline, deferredByLeaseMargin);
    }

    @Test
    void allSucceedingEventsArePublishedAndRecorded() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(3, 3, 0, 0, 0, 0, 0, 0, 0, 0));
        assertThat(publisher.published).containsExactly("A", "B", "C");
        assertThat(h.store.find("A").orElseThrow().status()).isEqualTo(OutboxStatus.PUBLISHED);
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

        assertThat(result).isEqualTo(summary(3, 1, 2, 1, 0, 0, 0, 0, 0, 0));
        assertThat(h.store.find("B").orElseThrow().lastError()).isEqualTo("upstream busy");
        assertThat(h.store.find("C").orElseThrow().lastError()).isEqualTo("bad shape");
        assertThat(h.store.find("C").orElseThrow().status()).isEqualTo(OutboxStatus.RETRY_WAIT);
    }

    @Test
    void aPublisherExceptionIsRetryableAndNoBodyReachesTheRecordedReason() {
        Harness h = new Harness("A");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            throw new IllegalStateException("payload {\"secret\":\"do-not-leak\"}");
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 0, 1, 0, 0, 0, 0, 0, 0, 0));
        String recorded = h.store.find("A").orElseThrow().lastError();
        assertThat(recorded).isEqualTo("IllegalStateException");
        assertThat(recorded).doesNotContain("secret").doesNotContain("do-not-leak");
    }

    @Test
    void aCompletionRecordFailureAfterPublishingIsCountedSeparately() {
        Harness h = new Harness("A");
        h.port.failMarkPublished = true;
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 1, 0, 0, 0, 0, 1, 0, 0, 0));
        assertThat(publisher.published).containsExactly("A");
        // 완료 기록이 없으니 임대가 만료되면 다시 집힌다(중복 발행 가능성을 결과에 드러낸다).
        assertThat(h.store.find("A").orElseThrow().status()).isEqualTo(OutboxStatus.LEASED);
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

        assertThat(result).isEqualTo(summary(1, 1, 0, 0, 0, 1, 0, 0, 0, 0));
        assertThat(h.store.find("A").orElseThrow().owner()).isEqualTo("relay-2");
    }

    @Test
    void anEventThatReachesTheAttemptLimitIsReportedAsDead() {
        OutboxPolicy oneTry = new OutboxPolicy(1, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
        InMemoryOutboxAdapter store = new InMemoryOutboxAdapter(oneTry);
        store.appendIdempotent(event("A"));
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new RetryableFailure("still down"));

        RunSummary result = new OutboxRelayRunner(store, publisher, () -> T0, DEADLINE, NO_MARGIN)
                .runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(1, 0, 0, 0, 1, 0, 0, 0, 0, 0));
        assertThat(store.find("A").orElseThrow().status()).isEqualTo(OutboxStatus.DEAD);
    }

    @Test
    void theCallDeadlineStopsNewPublishesAndLeavesTheRestToLeaseExpiry() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            h.now.set(T0.plusSeconds(61)); // 첫 발행이 기한(60초)을 넘겼다
            return new Published();
        });

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(3, 1, 0, 0, 0, 0, 0, 0, 2, 0));
        assertThat(publisher.published).containsExactly("A");
        assertThat(h.store.find("B").orElseThrow().status()).isEqualTo(OutboxStatus.LEASED);

        // 임대 만료 뒤 다음 claim이 남긴 건을 다시 집는다.
        h.now.set(T0.plusSeconds(31));
        assertThat(h.store.claimDue(h.now.get(), 10, "relay-2")).extracting(ClaimedEvent::eventId)
                .containsExactly("B", "C");
    }

    @Test
    void aLeaseNearExpiryIsNotPublishedAndIsLeftForTheNextClaim() {
        Harness h = new Harness("A", "B", "C");
        ScriptedPublisher publisher = new ScriptedPublisher(e -> {
            h.now.set(T0.plusSeconds(21)); // 임대 만료(30초)까지 9초 남는다. 여유 10초보다 짧다.
            return new Published();
        });

        RunSummary result = h.runner(publisher, DEADLINE, Duration.ofSeconds(10)).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(3, 1, 0, 0, 0, 0, 0, 0, 0, 2));
        assertThat(publisher.published).containsExactly("A");
    }

    @Test
    void anEmptyClaimReturnsAZeroSummaryAndPublishesNothing() {
        Harness h = new Harness();
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        RunSummary result = h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(10, "relay-1");

        assertThat(result).isEqualTo(summary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        assertThat(publisher.published).isEmpty();
    }

    @Test
    void theRunnerRejectsAZeroCallDeadlineAndANegativeLimit() {
        Harness h = new Harness();
        ScriptedPublisher publisher = new ScriptedPublisher(e -> new Published());

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        new OutboxRelayRunner(h.port, publisher, h.now::get, Duration.ZERO, NO_MARGIN))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        h.runner(publisher, DEADLINE, NO_MARGIN).runOnce(0, "relay-1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
