package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler.Outcome;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciliationRunner;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciliationRunner.RunSummary;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** O-4 reconciliation pass: default OFF, no lock, at most 20 reads per second (contract §3.6). */
class AccountStatusReconciliationRunnerTest {

    /** Fake monotonic clock. A sleep advances it, so the read timing can be checked. */
    private static final class FakeTime {
        long now = 1_000_000_000L;
        final List<Long> sleeps = new ArrayList<>();

        void sleep(long nanos) {
            sleeps.add(nanos);
            now += nanos;
        }
    }

    private static List<UUID> accounts(int count) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(UUID.randomUUID());
        }
        return ids;
    }

    @Test
    void disabledByDefaultReadsNothing() {
        FakeTime time = new FakeTime();
        List<UUID> reads = new ArrayList<>();
        AccountStatusReconciliationRunner runner = new AccountStatusReconciliationRunner(
                false, id -> {
                    reads.add(id);
                    return Outcome.IN_SYNC;
                }, () -> time.now, time::sleep);

        RunSummary summary = runner.runOnce(accounts(5));

        assertThat(runner.enabled()).isFalse();
        assertThat(summary).isEqualTo(new RunSummary(0, 0));
        assertThat(reads).isEmpty();
        assertThat(time.sleeps).isEmpty();
    }

    @Test
    void enabledPassSpacesReadsAtLeast50MillisecondsApart() {
        FakeTime time = new FakeTime();
        List<Long> readStarts = new ArrayList<>();
        AccountStatusReconciliationRunner runner = new AccountStatusReconciliationRunner(
                true, id -> {
                    readStarts.add(time.now);
                    time.now += 1_000_000L; // the reconcile itself takes 1 ms
                    return Outcome.IN_SYNC;
                }, () -> time.now, time::sleep);

        RunSummary summary = runner.runOnce(accounts(6));

        assertThat(summary).isEqualTo(new RunSummary(6, 0));
        for (int i = 1; i < readStarts.size(); i++) {
            assertThat(readStarts.get(i) - readStarts.get(i - 1))
                    .isGreaterThanOrEqualTo(AccountStatusReconciliationRunner.MIN_READ_INTERVAL_NANOS);
        }
        // 6 reads at 50 ms spacing is at most 20 reads in any one-second window.
        assertThat(readStarts.get(readStarts.size() - 1) - readStarts.get(0))
                .isGreaterThanOrEqualTo(5 * AccountStatusReconciliationRunner.MIN_READ_INTERVAL_NANOS);
    }

    @Test
    void oneFailingAccountIsCountedAndThePassContinues() {
        FakeTime time = new FakeTime();
        List<UUID> ids = accounts(3);
        List<UUID> reads = new ArrayList<>();
        AccountStatusReconciliationRunner runner = new AccountStatusReconciliationRunner(
                true, id -> {
                    reads.add(id);
                    if (id.equals(ids.get(1))) {
                        throw new IllegalStateException("simulated read failure");
                    }
                    return Outcome.IN_SYNC;
                }, () -> time.now, time::sleep);

        RunSummary summary = runner.runOnce(ids);

        assertThat(summary).isEqualTo(new RunSummary(3, 1));
        assertThat(reads).containsExactlyElementsOf(ids);
    }

    @Test
    void emptyEnabledPassDoesNotSleep() {
        FakeTime time = new FakeTime();
        AccountStatusReconciliationRunner runner = new AccountStatusReconciliationRunner(
                true, id -> Outcome.IN_SYNC, () -> time.now, time::sleep);

        assertThat(runner.runOnce(List.of())).isEqualTo(new RunSummary(0, 0));
        assertThat(time.sleeps).isEmpty();
    }
}
