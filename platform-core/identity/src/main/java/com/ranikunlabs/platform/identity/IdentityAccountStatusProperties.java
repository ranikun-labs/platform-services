package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the DynamoDB account-status mirror and identity handoff (RPL-447, RPL-449, RPL-561).
 *
 * <p>Everything is disabled by default. When {@code enabled} is true, the table names and the region are required,
 * and startup fails if any is missing. {@code clockSkewSeconds} (O-2) defaults to {@link #DEFAULT_CLOCK_SKEW_SECONDS}
 * when unset, and startup fails when it is outside {@link #MIN_CLOCK_SKEW_SECONDS}..{@link #MAX_CLOCK_SKEW_SECONDS} (fail-closed). Real table
 * names and ARNs are injected at runtime only. They are never hard-coded.
 */
@ConfigurationProperties(prefix = "platform.identity.account-status")
public record IdentityAccountStatusProperties(
        boolean enabled,
        String region,
        String accountStatusTable,
        String handoffTable,
        Long clockSkewSeconds,
        String endpointOverride
) {

    /** O-2 default: 10 seconds (contract platform-v2-auth-contract.md §5.5, decided 2026-12-10, DEC-170 effective 2026-12-18). */
    public static final long DEFAULT_CLOCK_SKEW_SECONDS = 10;
    /** O-2 upper bound: 30 seconds (same §5.5 block). Larger values stop startup. */
    public static final long MAX_CLOCK_SKEW_SECONDS = 30;

    /** O-2. The margin added to every revocation time is never shorter than this. Shorter values stop startup. */
    public static final long MIN_CLOCK_SKEW_SECONDS = 10;

    public IdentityAccountStatusProperties {
        if (clockSkewSeconds == null) {
            clockSkewSeconds = DEFAULT_CLOCK_SKEW_SECONDS;
        }
    }

    /** Fails fast when the feature is on but a required value is missing or out of range. */
    public void requireCompleteWhenEnabled() {
        if (!enabled) {
            return;
        }
        requireText(region, "platform.identity.account-status.region");
        requireText(accountStatusTable, "platform.identity.account-status.account-status-table");
        requireText(handoffTable, "platform.identity.account-status.handoff-table");
        if (clockSkewSeconds < MIN_CLOCK_SKEW_SECONDS || clockSkewSeconds > MAX_CLOCK_SKEW_SECONDS) {
            throw new IllegalStateException("platform.identity.account-status.clock-skew-seconds must be between "
                    + MIN_CLOCK_SKEW_SECONDS + " and " + MAX_CLOCK_SKEW_SECONDS + " (O-2)");
        }
    }

    private static void requireText(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required when account-status is enabled");
        }
    }
}
