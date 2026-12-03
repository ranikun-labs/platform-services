package com.ranikunlabs.platform.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/** Test-only state model. Its caller is a simulated trusted Finance flow, not a product boundary. */
class FinanceOneShotAdmissionSyntheticTest {
    private static final String QUESTION = "가상의 포트폴리오를 분산할 때 무엇을 고려해야 하나요?";
    private static final String RUN = "synthetic-run";
    private static final String SCOPE = "synthetic-finance";
    private static final UUID REQUEST = UUID.fromString("df6b94a4-7dd8-48bb-bcc1-0c76c8e66ce6");

    private static final class Admission {
        private enum State { CLOSED, READY, SPENT, SHUTDOWN }
        private final LongSupplier clock;
        private State state = State.CLOSED;
        private UUID request;
        private long deadline;
        Admission(LongSupplier clock) { this.clock = clock; }
        synchronized boolean armFromSimulatedTrustedFinance(UUID actualRequest, long windowNanos) {
            if (state != State.CLOSED || actualRequest == null || windowNanos <= 0) return false;
            long now = clock.getAsLong();
            try { deadline = Math.addExact(now, windowNanos); } catch (ArithmeticException e) { return false; }
            request = actualRequest;
            state = State.READY;
            return true;
        }
        synchronized boolean admit(UUID actualRequest, String run, String scope, String question) {
            if (state != State.READY) return false;
            if (clock.getAsLong() >= deadline) { state = State.SHUTDOWN; return false; }
            if (!request.equals(actualRequest) || !RUN.equals(run) || !SCOPE.equals(scope) || !QUESTION.equals(question)) return false;
            state = State.SPENT;
            return true;
        }
        synchronized void shutdown() { state = State.SHUTDOWN; }
    }

    @Test void rejectsPrematureForeignDuplicateExpiredAndShutdown() {
        var now = new AtomicLong(100);
        var gate = new Admission(now::get);
        assertThat(gate.admit(REQUEST, RUN, SCOPE, QUESTION)).isFalse();
        assertThat(gate.armFromSimulatedTrustedFinance(REQUEST, 10)).isTrue();
        assertThat(gate.admit(UUID.randomUUID(), RUN, SCOPE, QUESTION)).isFalse();
        assertThat(gate.admit(REQUEST, "foreign", SCOPE, QUESTION)).isFalse();
        assertThat(gate.admit(REQUEST, RUN, "foreign", QUESTION)).isFalse();
        assertThat(gate.admit(REQUEST, RUN, SCOPE, QUESTION + " ")).isFalse();
        assertThat(gate.admit(REQUEST, RUN, SCOPE, QUESTION)).isTrue();
        assertThat(gate.admit(REQUEST, RUN, SCOPE, QUESTION)).isFalse();
        var expired = new Admission(now::get);
        assertThat(expired.armFromSimulatedTrustedFinance(REQUEST, 10)).isTrue();
        now.set(110);
        assertThat(expired.admit(REQUEST, RUN, SCOPE, QUESTION)).isFalse();
        var closed = new Admission(now::get);
        assertThat(closed.armFromSimulatedTrustedFinance(REQUEST, 10)).isTrue();
        closed.shutdown();
        assertThat(closed.admit(REQUEST, RUN, SCOPE, QUESTION)).isFalse();
        assertThat(closed.armFromSimulatedTrustedFinance(REQUEST, 10)).isFalse();
    }

    @Test void onlyOneConcurrentCandidateWins() throws Exception {
        var gate = new Admission(() -> 1L);
        assertThat(gate.armFromSimulatedTrustedFinance(REQUEST, 10)).isTrue();
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> call = () -> { start.await(); return gate.admit(REQUEST, RUN, SCOPE, QUESTION); };
            Future<Boolean> a = executor.submit(call);
            Future<Boolean> b = executor.submit(call);
            start.countDown();
            assertThat((a.get(5, TimeUnit.SECONDS) ? 1 : 0) + (b.get(5, TimeUnit.SECONDS) ? 1 : 0)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }
}
