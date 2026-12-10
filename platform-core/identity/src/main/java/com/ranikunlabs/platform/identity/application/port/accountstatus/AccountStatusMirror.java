package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

/**
 * One account's row in the DynamoDB mirror (contract §17.2.a).
 *
 * <p>Markers are epoch seconds and may be absent ({@code null}) when the account was never blocked.
 * A {@code null} marker is not a denial reason by itself (contract §3.5).
 */
public record AccountStatusMirror(
        AccountStatus status,
        long version,
        Long revokedAfter,
        Long mcpRevokedAfter
) {
}
