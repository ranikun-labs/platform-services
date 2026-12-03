package com.ranikunlabs.platform.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Test-only synthetic coordinator. This is not a product cancellation or HTTP contract. */
class SyntheticCancellationSeamTest {
    private static final class Fixture {
        private boolean terminal;
        private final AtomicInteger terminals = new AtomicInteger();
        private final AtomicInteger dispatches = new AtomicInteger();
        private final AtomicInteger providerAdmissions = new AtomicInteger();
        private final AtomicInteger publications = new AtomicInteger();
        private final AtomicInteger completions = new AtomicInteger();
        private final CountDownLatch admitted = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        synchronized void cancel() {
            if (!terminal) { terminal = true; terminals.incrementAndGet(); }
        }
        void execute() throws InterruptedException {
            synchronized (this) {
                if (terminal) return;
                dispatches.incrementAndGet();
                providerAdmissions.incrementAndGet();
            }
            admitted.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("synthetic response was not released");
            synchronized (this) {
                if (!terminal) {
                    publications.incrementAndGet();
                    terminal = true;
                    terminals.incrementAndGet();
                }
                completions.incrementAndGet();
            }
        }
    }

    @Test void cancelledBeforeDispatchDoesNotReachSyntheticProvider() throws Exception {
        var f = new Fixture();
        f.cancel();
        f.execute();
        f.cancel();
        assertThat(f.terminals.get()).isEqualTo(1);
        assertThat(f.dispatches.get()).isZero();
        assertThat(f.providerAdmissions.get()).isZero();
        assertThat(f.publications.get()).isZero();
    }

    @Test void lateSyntheticResponseAfterCancellationIsNotPublished() throws Exception {
        var f = new Fixture();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var result = executor.submit(() -> { f.execute(); return null; });
            assertThat(f.admitted.await(5, TimeUnit.SECONDS)).isTrue();
            f.cancel();
            f.release.countDown();
            result.get(5, TimeUnit.SECONDS);
            assertThat(f.terminals.get()).isEqualTo(1);
            assertThat(f.dispatches.get()).isEqualTo(1);
            assertThat(f.providerAdmissions.get()).isEqualTo(1);
            assertThat(f.completions.get()).isEqualTo(1);
            assertThat(f.publications.get()).isZero();
        } finally {
            f.release.countDown();
            executor.shutdownNow();
        }
    }
}
