package com.ranikunlabs.platform.foundation.outbox.testkit;

import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import com.ranikunlabs.platform.foundation.outbox.DeadPage;
import com.ranikunlabs.platform.foundation.outbox.OutboxRecord;
import com.ranikunlabs.platform.foundation.outbox.FailureOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxConflictException;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxPublisher;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayRunner;
import com.ranikunlabs.platform.foundation.outbox.OutboxStatus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Outbox 어댑터 계약 시험(TCK). 모든 어댑터는 이 클래스를 상속하고 {@link #newSubject}만 구현해 같은 시험을 통과해야 한다.
 *
 * <p>시각은 테스트가 정한다(포트는 시계를 읽지 않는다). 모든 시각은 밀리초 단위다.
 * 각 테스트는 새 Subject를 받으므로 테스트끼리 상태를 공유하지 않는다.
 */
public abstract class OutboxContractSuite {

    /** 어댑터 한 개와 그 기록 경로. 구현은 테스트 클래스 안에서 만든다. */
    public interface Subject {
        OutboxRelayPort relay();

        /** 한 트랜잭션으로 기록한다. 같은 eventId가 있거나 묶음 안에 중복이 있으면 {@link OutboxConflictException}이다. */
        void appendInTransaction(List<OutboxEvent> events);

        AppendOutcome appendIdempotent(OutboxEvent event);
    }

    /** 시험에 쓰는 정책. 값은 시험이 정한 것이지 모듈 기본값이 아니다. */
    protected static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10), Duration.ofSeconds(60)), Duration.ofSeconds(30));

    protected static final Instant T0 = Instant.ofEpochMilli(1_798_000_000_000L);

    /** 주어진 정책으로 새 어댑터 한 벌을 만든다. */
    protected abstract Subject newSubject(OutboxPolicy policy);

    protected Subject subject() {
        return newSubject(POLICY);
    }

    protected static OutboxEvent event(String id, Instant createdAt) {
        return new OutboxEvent(id, "notification.requested", "account-1", "{\"n\":\"" + id + "\"}", createdAt);
    }

    protected static String freshId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "");
    }

    // ---- (1) 기록 -------------------------------------------------------------------------

    @Test
    public void appendedEventIsClaimedOnceWhenDue() {
        Subject s = subject();
        OutboxEvent e = event(freshId("A"), T0);
        s.appendInTransaction(List.of(e));

        List<ClaimedEvent> first = s.relay().claimDue(T0, 10, "relay-1");
        assertThat(first).hasSize(1);
        assertThat(first.get(0).eventId()).isEqualTo(e.eventId());
        assertThat(first.get(0).fence()).isEqualTo(1);
        assertThat(first.get(0).attempt()).isEqualTo(1);
        assertThat(s.relay().claimDue(T0, 10, "relay-1")).as("held lease is not claimable").isEmpty();
    }

    @Test
    public void eventNotYetDueIsNotClaimed() {
        Subject s = subject();
        OutboxEvent later = event(freshId("LATER"), T0.plusMillis(5_000));
        s.appendInTransaction(List.of(later));

        assertThat(s.relay().claimDue(T0, 10, "relay-1")).isEmpty();
        assertThat(s.relay().claimDue(T0.plusMillis(5_000), 10, "relay-1")).hasSize(1);
    }

    @Test
    public void claimRespectsTheLimit() {
        Subject s = subject();
        s.appendInTransaction(List.of(event(freshId("L1"), T0), event(freshId("L2"), T0), event(freshId("L3"), T0)));

        assertThat(s.relay().claimDue(T0, 2, "relay-1")).hasSize(2);
        assertThat(s.relay().claimDue(T0, 2, "relay-1")).hasSize(1);
    }

    @Test
    public void idempotentAppendOfSameContentIsANoOpThatDoesNotResetState() {
        Subject s = subject();
        OutboxEvent e = event(freshId("IDEM"), T0);
        assertThat(s.appendIdempotent(e)).isEqualTo(AppendOutcome.APPENDED);

        ClaimedEvent claimed = s.relay().claimDue(T0, 1, "relay-1").get(0);
        assertThat(s.relay().markPublished(claimed, T0.plusMillis(100))).isTrue();

        assertThat(s.appendIdempotent(e)).isEqualTo(AppendOutcome.ALREADY_PRESENT_SAME_CONTENT);
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.PUBLISHED));
    }

    @Test
    public void idempotentAppendWithDifferentContentIsRejectedAndLeavesRecordAlone() {
        Subject s = subject();
        String id = freshId("DIFF");
        OutboxEvent original = event(id, T0);
        s.appendIdempotent(original);
        OutboxEvent changed = new OutboxEvent(id, "notification.requested", "account-1", "{\"n\":\"changed\"}", T0);

        assertThat(s.appendIdempotent(changed)).isEqualTo(AppendOutcome.CONFLICT_DIFFERENT_CONTENT);
        assertThat(s.relay().find(id)).hasValueSatisfying(r -> assertThat(r.event()).isEqualTo(original));
    }

    @Test
    public void transactionalDuplicateRejectsTheWholeBatch() {
        Subject s = subject();
        String existing = freshId("EXIST");
        s.appendInTransaction(List.of(event(existing, T0)));
        String fresh = freshId("NEW");

        assertThatThrownBy(() -> s.appendInTransaction(List.of(event(fresh, T0), event(existing, T0))))
                .isInstanceOf(OutboxConflictException.class);
        assertThat(s.relay().find(fresh)).as("nothing from the rejected batch is stored").isEmpty();
    }

    @Test
    public void duplicateInsideOneBatchIsRejected() {
        Subject s = subject();
        String id = freshId("TWICE");
        assertThatThrownBy(() -> s.appendInTransaction(List.of(event(id, T0), event(id, T0))))
                .isInstanceOf(OutboxConflictException.class);
        assertThat(s.relay().find(id)).isEmpty();
    }

    // ---- (2) 동시 claim ------------------------------------------------------------------

    @Test
    public void twoRelaysClaimingAtOnceOwnEachEventExactlyOnce() throws Exception {
        Subject s = subject();
        int count = 20;
        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            events.add(event(freshId("RACE" + i), T0));
        }
        s.appendInTransaction(events);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<List<ClaimedEvent>> a = pool.submit(() -> {
                start.await();
                return s.relay().claimDue(T0, count, "relay-A");
            });
            Future<List<ClaimedEvent>> b = pool.submit(() -> {
                start.await();
                return s.relay().claimDue(T0, count, "relay-B");
            });
            start.countDown();
            List<ClaimedEvent> all = new ArrayList<>(a.get(60, TimeUnit.SECONDS));
            all.addAll(b.get(60, TimeUnit.SECONDS));

            Set<String> ids = all.stream().map(ClaimedEvent::eventId).collect(Collectors.toSet());
            assertThat(all).as("no event claimed twice").hasSize(ids.size());
            assertThat(ids).as("every event claimed by one relay").hasSize(count);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- (3) 발행 완료와 낡은 임대 ----------------------------------------------------------

    @Test
    public void publishedEventIsNotClaimedAgain() {
        Subject s = subject();
        OutboxEvent e = event(freshId("PUB"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent claimed = s.relay().claimDue(T0, 1, "relay-1").get(0);

        assertThat(s.relay().markPublished(claimed, T0.plusMillis(10))).isTrue();
        assertThat(s.relay().claimDue(T0.plusMillis(10_000_000), 10, "relay-1")).isEmpty();
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r -> {
            assertThat(r.status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(r.publishedAt()).isEqualTo(T0.plusMillis(10));
        });
    }

    @Test
    public void leaseExpiryAllowsReclaimWithAHigherFence() {
        Subject s = subject();
        OutboxEvent e = event(freshId("EXP"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent first = s.relay().claimDue(T0, 1, "relay-A").get(0);

        assertThat(s.relay().claimDue(T0.plusMillis(29_000), 1, "relay-B")).as("lease still held").isEmpty();
        ClaimedEvent second = s.relay().claimDue(T0.plusMillis(31_000), 1, "relay-B").get(0);

        assertThat(second.fence()).isGreaterThan(first.fence());
        assertThat(second.attempt()).isEqualTo(2);
    }

    @Test
    public void staleRelayCannotPublishOrFailAfterAnotherRelayReclaimed() {
        Subject s = subject();
        OutboxEvent e = event(freshId("STALE"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent stale = s.relay().claimDue(T0, 1, "relay-A").get(0);
        ClaimedEvent owner = s.relay().claimDue(T0.plusMillis(31_000), 1, "relay-B").get(0);

        assertThat(s.relay().markPublished(stale, T0.plusMillis(31_100))).isFalse();
        assertThat(s.relay().markFailed(stale, T0.plusMillis(31_100), "late")).isInstanceOf(FailureOutcome.LostLease.class);
        assertThat(s.relay().markPublished(owner, T0.plusMillis(31_200))).isTrue();
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.PUBLISHED));
    }

    @Test
    public void crashBetweenClaimAndPublishIsRedeliveredAfterLeaseExpiry() {
        Subject s = subject();
        OutboxEvent e = event(freshId("CRASH"), T0);
        s.appendInTransaction(List.of(e));
        // 릴레이 A가 임대를 얻고 발행 직전에 죽는다. 발행 완료 기록은 없다.
        ClaimedEvent crashed = s.relay().claimDue(T0, 1, "relay-A").get(0);

        ClaimedEvent redelivered = s.relay().claimDue(T0.plusMillis(31_000), 1, "relay-B").get(0);
        assertThat(redelivered.eventId()).as("at-least-once: same event is delivered again").isEqualTo(crashed.eventId());
        assertThat(s.relay().markPublished(redelivered, T0.plusMillis(31_500))).isTrue();
    }

    @Test
    public void markPublishedWithAForgedFenceFailsAndLeavesStateAlone() {
        Subject s = subject();
        OutboxEvent e = event(freshId("FORGE"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent real = s.relay().claimDue(T0, 1, "relay-1").get(0);
        ClaimedEvent forged = new ClaimedEvent(e, real.fence() + 7, real.attempt(), real.leaseUntil());

        assertThat(s.relay().markPublished(forged, T0.plusMillis(5))).isFalse();
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.LEASED));
    }

    // ---- (4) 실패·재시도·DEAD ---------------------------------------------------------------

    @Test
    public void failureSchedulesRetryWithBackoffBeforeWhichItIsNotClaimable() {
        Subject s = subject();
        OutboxEvent e = event(freshId("RETRY"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent first = s.relay().claimDue(T0, 1, "relay-1").get(0);

        FailureOutcome outcome = s.relay().markFailed(first, T0, "throttled");
        assertThat(outcome).isEqualTo(new FailureOutcome.RetryScheduled(T0.plusSeconds(10)));
        assertThat(s.relay().claimDue(T0.plusMillis(9_999), 1, "relay-1")).isEmpty();
        ClaimedEvent second = s.relay().claimDue(T0.plusSeconds(10), 1, "relay-1").get(0);
        assertThat(second.attempt()).isEqualTo(2);
    }

    @Test
    public void retryExhaustionMarksDeadAndNeverClaimsAgain() {
        Subject s = newSubject(new OutboxPolicy(2, List.of(Duration.ofSeconds(1)), Duration.ofSeconds(30)));
        OutboxEvent e = event(freshId("DEAD"), T0);
        s.appendInTransaction(List.of(e));

        ClaimedEvent first = s.relay().claimDue(T0, 1, "relay-1").get(0);
        assertThat(s.relay().markFailed(first, T0, "boom")).isInstanceOf(FailureOutcome.RetryScheduled.class);
        ClaimedEvent second = s.relay().claimDue(T0.plusSeconds(1), 1, "relay-1").get(0);
        assertThat(s.relay().markFailed(second, T0.plusSeconds(1), "boom again")).isInstanceOf(FailureOutcome.Dead.class);

        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.DEAD));
        assertThat(s.relay().claimDue(T0.plusSeconds(100_000), 10, "relay-1")).isEmpty();
    }

    @Test
    public void expiredLeaseAtTheAttemptLimitBecomesDeadInsteadOfBeingReclaimed() {
        Subject s = newSubject(new OutboxPolicy(1, List.of(Duration.ofSeconds(1)), Duration.ofSeconds(30)));
        OutboxEvent e = event(freshId("LIMIT"), T0);
        s.appendInTransaction(List.of(e));
        s.relay().claimDue(T0, 1, "relay-A");

        assertThat(s.relay().claimDue(T0.plusSeconds(31), 1, "relay-B")).isEmpty();
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.DEAD));
    }

    @Test
    public void markFailedWithAForgedFenceReportsLostLeaseAndLeavesStateAlone() {
        Subject s = subject();
        OutboxEvent e = event(freshId("FAILFORGE"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent real = s.relay().claimDue(T0, 1, "relay-1").get(0);
        ClaimedEvent forged = new ClaimedEvent(e, real.fence() + 1, real.attempt(), real.leaseUntil());

        assertThat(s.relay().markFailed(forged, T0, "x")).isInstanceOf(FailureOutcome.LostLease.class);
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.LEASED));
    }

    // ---- (5) 공정성: 샤드 기아 방지 ------------------------------------------------------------

    /**
     * 공정성의 최소 조건: 새 건이 계속 들어와도 오래된 건은 적체 건수+1번 안에 임대된다.
     * 샤드 기아의 결정적 시험은 DynamoOutboxFairnessTest다(인메모리는 샤드가 없다).
     */
    @Test
    public void oldRecordBehindABacklogIsNotStarvedWhileNewWorkKeepsArriving() {
        Subject s = subject();
        int backlog = 12;
        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < backlog; i++) {
            events.add(event(freshId("BACK" + i), T0));
        }
        OutboxEvent old = event(freshId("OLD"), T0.minusMillis(60_000));
        events.add(old);
        s.appendInTransaction(events);

        boolean claimed = false;
        for (int call = 0; call <= backlog && !claimed; call++) {
            List<ClaimedEvent> got = s.relay().claimDue(T0, 1, "relay-1");
            assertThat(got).hasSizeLessThanOrEqualTo(1);
            claimed = got.stream().anyMatch(c -> c.eventId().equals(old.eventId()));
            // 새 건을 계속 넣어 적체가 줄지 않게 한다.
            s.appendInTransaction(List.of(event(freshId("IN" + call), T0)));
        }
        assertThat(claimed).as("old record claimed within backlog+1 single claims under inflow").isTrue();
    }

    // ---- (4) DEAD 조회·재처리 ----------------------------------------------------------------

    @Test
    public void deadRecordsArePagedAndNeverClaimedUntilRequeued() {
        Subject s = newSubject(new OutboxPolicy(1, List.of(Duration.ofSeconds(1)), Duration.ofSeconds(30)));
        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            events.add(event(freshId("DEADP" + i), T0));
        }
        s.appendInTransaction(events);
        for (int i = 0; i < 3; i++) {
            ClaimedEvent c = s.relay().claimDue(T0, 1, "relay-1").get(0);
            assertThat(s.relay().markFailed(c, T0, "boom")).isInstanceOf(FailureOutcome.Dead.class);
        }

        DeadPage first = s.relay().listDead(null, 2);
        assertThat(first.records()).hasSize(2);
        assertThat(first.nextCursor()).isNotNull();
        DeadPage second = s.relay().listDead(first.nextCursor(), 2);
        assertThat(second.records()).hasSize(1);
        assertThat(second.nextCursor()).isNull();
        Set<String> seen = new java.util.HashSet<>();
        first.records().forEach(r -> seen.add(r.event().eventId()));
        second.records().forEach(r -> seen.add(r.event().eventId()));
        assertThat(seen).hasSize(3);
        assertThat(first.records()).allMatch(r -> r.status() == OutboxStatus.DEAD);

        assertThat(s.relay().claimDue(T0.plusSeconds(100_000), 10, "relay-1")).as("DEAD is never claimed").isEmpty();

        OutboxRecord target = first.records().get(0);
        assertThat(s.relay().requeueDead(target.event().eventId(), target.fence() + 1, T0)).as("stale fence").isFalse();
        assertThat(s.relay().requeueDead(target.event().eventId(), target.fence(), T0.plusSeconds(5))).isTrue();
        assertThat(s.relay().find(target.event().eventId())).hasValueSatisfying(r -> {
            assertThat(r.status()).isEqualTo(OutboxStatus.PENDING);
            assertThat(r.attempt()).as("requeue starts a new attempt cycle").isZero();
            assertThat(r.fence()).isEqualTo(target.fence() + 1);
            assertThat(r.lastError()).as("last error kept as evidence").isEqualTo("boom");
        });
        assertThat(s.relay().requeueDead(target.event().eventId(), target.fence(), T0)).as("not DEAD any more").isFalse();
        List<ClaimedEvent> again = s.relay().claimDue(T0.plusSeconds(5), 10, "relay-2");
        assertThat(again).extracting(ClaimedEvent::eventId).containsExactly(target.event().eventId());
        assertThat(again.get(0).attempt()).isEqualTo(1);
    }

    // ---- (5) attempt와 lastError의 의미 ------------------------------------------------------

    @Test
    public void claimPathDeadKeepsTheLastErrorOfTheFailedPublish() {
        Subject s = newSubject(new OutboxPolicy(2, List.of(Duration.ofSeconds(1)), Duration.ofSeconds(30)));
        OutboxEvent e = event(freshId("LASTERR"), T0);
        s.appendInTransaction(List.of(e));
        ClaimedEvent first = s.relay().claimDue(T0, 1, "relay-1").get(0);
        assertThat(s.relay().markFailed(first, T0, "boom-1")).isInstanceOf(FailureOutcome.RetryScheduled.class);
        s.relay().claimDue(T0.plusSeconds(1), 1, "relay-2");

        // 두 번째 임대가 만료됐고 한도(2)에 닿았다. claim 경로에서 DEAD가 되며 마지막 오류는 그대로여야 한다.
        assertThat(s.relay().claimDue(T0.plusSeconds(32), 1, "relay-3")).isEmpty();
        assertThat(s.relay().find(e.eventId())).hasValueSatisfying(r -> {
            assertThat(r.status()).isEqualTo(OutboxStatus.DEAD);
            assertThat(r.attempt()).as("attempt counts committed leases").isEqualTo(2);
            assertThat(r.lastError()).isEqualTo("boom-1");
        });
    }

    // ---- (4) 1MB를 넘는 DEAD 목록 ------------------------------------------------------------

    @Test
    public void deadRecordsLargerThanOneResponsePageAreAllReachedUntilTheCursorIsNull() {
        Subject s = newSubject(new OutboxPolicy(1, List.of(Duration.ofSeconds(1)), Duration.ofSeconds(30)));
        String bigPayload = "x".repeat(40_000);
        int count = 30;
        List<OutboxEvent> events = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            events.add(new OutboxEvent(freshId("BIG" + i), "notification.requested", "account-1", bigPayload, T0));
        }
        s.appendInTransaction(events);
        for (int i = 0; i < count; i++) {
            ClaimedEvent c = s.relay().claimDue(T0, 1, "relay-1").get(0);
            assertThat(s.relay().markFailed(c, T0, "boom")).isInstanceOf(FailureOutcome.Dead.class);
        }

        // 한 응답의 합계가 1MB를 넘도록 limit을 크게 잡는다. 개수가 limit보다 적은 페이지가 나와도 커서가 null일 때까지 읽는다.
        Set<String> seen = new java.util.HashSet<>();
        String cursor = null;
        for (int page = 0; page < 100; page++) {
            DeadPage result = s.relay().listDead(cursor, count);
            result.records().forEach(r -> seen.add(r.event().eventId()));
            cursor = result.nextCursor();
            if (cursor == null) {
                break;
            }
        }
        assertThat(seen).as("every DEAD record reached before the cursor is null").hasSize(count);
    }

    // ---- (6) 실행 요약: "할 일 없음"과 "조회 한도를 다 쓰고 발행 0건"의 구분 ---------------------------

    /**
     * 처음 {@code visibleClaims}번 뒤의 claim을 "상한에 걸려 빔"으로 바꾸는 위임자. 나머지는 실제 어댑터가 처리한다.
     * 인메모리 어댑터에는 조회 상한이 없어, 두 어댑터에 같은 조건을 주려고 둔다.
     * 실제 색인이 막혀 상한에 걸리는 경우는 OutboxRelayThroughputTest가 본다.
     */
    private static final class CappedAfter implements OutboxRelayPort {
        private final OutboxRelayPort delegate;
        private int visibleClaims;

        CappedAfter(OutboxRelayPort delegate, int visibleClaims) {
            this.delegate = delegate;
            this.visibleClaims = visibleClaims;
        }

        @Override
        public ClaimBatch claimBatch(Instant now, int limit, String relayId) {
            return visibleClaims-- > 0 ? delegate.claimBatch(now, limit, relayId) : new ClaimBatch(List.of(), true);
        }

        @Override
        public List<ClaimedEvent> claimDue(Instant now, int limit, String relayId) {
            return claimBatch(now, limit, relayId).claimed();
        }

        @Override
        public boolean markPublished(ClaimedEvent claimed, Instant now) {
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
        public Optional<OutboxRecord> find(String eventId) {
            return delegate.find(eventId);
        }
    }

    private static OutboxRelayRunner.RunSummary run(OutboxRelayPort port, OutboxPublisher.PublishOutcome outcome,
                                                    Supplier<Instant> clock) {
        return new OutboxRelayRunner(port, event -> outcome, clock, Duration.ofSeconds(20), Duration.ofSeconds(5))
                .runOnce(10, "relay-1");
    }

    private static final Instant RUN_AT = T0.plusSeconds(1);

    @Test
    public void aRunOverAnEmptyQueueIsNotStalled() {
        OutboxRelayRunner.RunSummary summary = run(subject().relay(), new OutboxPublisher.Published(), () -> RUN_AT);

        assertThat(summary.claimed()).isZero();
        assertThat(summary.deadlineReached()).isFalse();
        assertThat(summary.emptyClaimLimitReached()).isFalse();
        assertThat(summary.stalled()).isFalse();
    }

    @Test
    public void aRunThatPublishesAndDrainsTheQueueIsNotStalled() {
        Subject s = subject();
        s.appendInTransaction(List.of(event(freshId("OK1"), T0), event(freshId("OK2"), T0)));

        OutboxRelayRunner.RunSummary summary = run(s.relay(), new OutboxPublisher.Published(), () -> RUN_AT);

        assertThat(summary.published()).isEqualTo(2);
        assertThat(summary.emptyClaimLimitReached()).isFalse();
        assertThat(summary.stalled()).isFalse();
    }

    @Test
    public void aRunEndedByItsDeadlineIsReportedAsDeadlineNotAsStall() {
        Subject s = subject();
        s.appendInTransaction(List.of(event(freshId("LATE"), T0)));
        Instant[] now = {RUN_AT.minusSeconds(20)};
        // 시계를 읽을 때마다 20초 간다. 첫 임대 전에 기한(20초)에 닿는다.
        OutboxRelayRunner.RunSummary summary = run(s.relay(), new OutboxPublisher.Published(),
                () -> now[0] = now[0].plusSeconds(20));

        assertThat(summary.claimed()).isZero();
        assertThat(summary.deadlineReached()).isTrue();
        assertThat(summary.emptyClaimLimitReached()).isFalse();
        assertThat(summary.stalled()).isFalse();
    }

    @Test
    public void aRunThatUsesUpItsEmptyClaimsWithoutPublishingIsStalledAndLeavesTheEventPending() {
        Subject s = subject();
        OutboxEvent hidden = event(freshId("HIDDEN"), T0);
        s.appendInTransaction(List.of(hidden));

        OutboxRelayRunner.RunSummary summary = run(new CappedAfter(s.relay(), 0), new OutboxPublisher.Published(), () -> RUN_AT);

        assertThat(summary.claimed()).isZero();
        assertThat(summary.deadlineReached()).isFalse();
        assertThat(summary.emptyClaimLimitReached()).isTrue();
        assertThat(summary.stalled()).isTrue();
        assertThat(s.relay().find(hidden.eventId())).hasValueSatisfying(r ->
                assertThat(r.status()).isEqualTo(OutboxStatus.PENDING));
    }

    @Test
    public void usingUpTheEmptyClaimsIsAStallOnlyWhenNothingWasPublished() {
        Subject published = subject();
        published.appendInTransaction(List.of(event(freshId("SENT"), T0)));
        OutboxRelayRunner.RunSummary sent = run(new CappedAfter(published.relay(), 1), new OutboxPublisher.Published(), () -> RUN_AT);
        assertThat(sent.published()).isEqualTo(1);
        assertThat(sent.emptyClaimLimitReached()).isTrue();
        assertThat(sent.stalled()).isFalse();

        Subject failed = subject();
        failed.appendInTransaction(List.of(event(freshId("FAILED"), T0)));
        OutboxRelayRunner.RunSummary retried = run(new CappedAfter(failed.relay(), 1),
                new OutboxPublisher.RetryableFailure("throttled"), () -> RUN_AT);
        assertThat(retried.retried()).isEqualTo(1);
        assertThat(retried.stalled()).as("claimed but nothing left the outbox").isTrue();
    }
}
