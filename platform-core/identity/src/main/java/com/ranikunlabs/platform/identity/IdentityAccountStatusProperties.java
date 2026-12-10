package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the DynamoDB account-status mirror and identity handoff (RPL-447, RPL-449).
 *
 * <p>Everything is disabled by default. When {@code enabled} is true, the table names, the region, and
 * {@code clockSkewSeconds} (O-2, no default) are required, and startup fails if any is missing. Real table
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
        if (clockSkewSeconds < 0) {
            throw new IllegalStateException("platform.identity.account-status.clock-skew-seconds must not be negative");
        }
    }

    private static void requireText(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required when account-status is enabled");
        }
    }
}
