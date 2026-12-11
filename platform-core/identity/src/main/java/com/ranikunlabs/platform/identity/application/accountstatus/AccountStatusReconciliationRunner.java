package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler.Outcome;

import java.util.Objects;
import java.util.UUID;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/**
 * One pass of account-status reconciliation over a list of accounts (contract §3.6, O-4, RPL-449).
 *
 * <p>Rules that this class enforces:
 * <ul>
 *   <li>Default OFF. When {@code enabled} is false, {@link #runOnce} reads nothing and writes nothing.</li>
 *   <li>No distributed lock. Overlapping runs are safe because every account is handled under its Aurora row
 *       lock and with conditional mirror writes (§3.6).</li>
 *   <li>Mirror reads are capped at 20 per second. The gap between two read starts is at least 50 ms.</li>
 *   <li>A failure on one account is counted and the pass continues. The caller raises the alert.</li>
 * </ul>
 *
 * <p>The caller supplies the account ids in Aurora {@code id} order (keyset paging). This class does no
 * DynamoDB Scan or Query. The timing trigger (startup, Wake, and a 15-minute period measured from the end of
 * the previous run) is not wired here. See the PR's NOT_DONE list.
 */
public class AccountStatusReconciliationRunner {

    /** 20 reads per second means at least 50 ms between read starts (contract O-4). */
    public static final long MIN_READ_INTERVAL_NANOS = 50_000_000L;

    /** Reconciles one account. The production value is {@link AccountStatusReconciler#reconcile}. */
    @FunctionalInterface
    public interface Step {
        Outcome reconcile(UUID accountId);
    }

    /** Result of one pass. {@code failed} greater than zero means the caller should raise an alert. */
    public record RunSummary(int processed, int failed) {
    }

    private final boolean enabled;
    private final Step step;
    private final LongSupplier nanoTime;
    private final LongConsumer sleepNanos;
    private boolean started;
    private long lastReadStartNanos;

    public AccountStatusReconciliationRunner(
            boolean enabled,
            Step step,
            LongSupplier nanoTime,
            LongConsumer sleepNanos
    ) {
        this.enabled = enabled;
        this.step = Objects.requireNonNull(step);
        this.nanoTime = Objects.requireNonNull(nanoTime);
        this.sleepNanos = Objects.requireNonNull(sleepNanos);
    }

    public boolean enabled() {
        return enabled;
    }

    public RunSummary runOnce(Iterable<UUID> accountIdsInAuroraIdOrder) {
        Objects.requireNonNull(accountIdsInAuroraIdOrder);
        if (!enabled) {
            return new RunSummary(0, 0);
        }
        int processed = 0;
        int failed = 0;
        for (UUID accountId : accountIdsInAuroraIdOrder) {
            throttle();
            lastReadStartNanos = nanoTime.getAsLong();
            started = true;
            try {
                step.reconcile(accountId);
            } catch (RuntimeException failure) {
                failed++;
            }
            processed++;
        }
        return new RunSummary(processed, failed);
    }

    private void throttle() {
        if (!started) {
            return;
        }
        long elapsed = nanoTime.getAsLong() - lastReadStartNanos;
        if (elapsed < MIN_READ_INTERVAL_NANOS) {
            sleepNanos.accept(MIN_READ_INTERVAL_NANOS - elapsed);
        }
    }
}
