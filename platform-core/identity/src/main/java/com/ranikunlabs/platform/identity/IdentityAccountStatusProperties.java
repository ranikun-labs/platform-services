package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the DynamoDB account-status mirror and identity handoff (RPL-447, RPL-449).
 *
 * <p>Everything is disabled by default. When {@code enabled} is true, the table names, the region, and
 * {@code clockSkewSeconds} (no default, at least 10 per O-2) are required, and startup fails if any is missing. Real table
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

    /** O-2. The margin added to every revocation time is never shorter than this. */
    public static final long MIN_CLOCK_SKEW_SECONDS = 10;

    /** Fails fast when the feature is on but a required value is missing. */
    public void requireCompleteWhenEnabled() {
        if (!enabled) {
            return;
        }
        requireText(region, "platform.identity.account-status.region");
        requireText(accountStatusTable, "platform.identity.account-status.account-status-table");
        requireText(handoffTable, "platform.identity.account-status.handoff-table");
        if (clockSkewSeconds == null) {
            throw new IllegalStateException(
                    "platform.identity.account-status.clock-skew-seconds (O-2) is required when enabled; it has no default");
        }
        if (clockSkewSeconds < MIN_CLOCK_SKEW_SECONDS) {
            throw new IllegalStateException("platform.identity.account-status.clock-skew-seconds must be at least "
                    + MIN_CLOCK_SKEW_SECONDS);
        }
    }

    private static void requireText(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required when account-status is enabled");
        }
    }
}
