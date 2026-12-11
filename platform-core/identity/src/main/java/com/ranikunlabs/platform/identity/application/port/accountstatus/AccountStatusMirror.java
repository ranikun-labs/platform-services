package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

/**
 * One account's row in the DynamoDB mirror (contract §17.2.a).
 *
 * <p>Markers are epoch seconds and may be absent ({@code null}) when the account was never blocked.
 * A {@code null} marker is not a denial reason by itself (contract §3.5).
 *
 * <p>{@code devAiAccess} is the Dev AI eligibility copy (contract §3.10, O-18). Allowing is only the
 * exact value {@code "GRANTED"}. Absent ({@code null}), {@code "REVOKED"}, and other values all deny.
 * Account-status writers never change this attribute, and eligibility writers never change
 * {@code accountStatus} or {@code revokedAfter}.
 */
public record AccountStatusMirror(
        AccountStatus status,
        long version,
        Long revokedAfter,
        Long mcpRevokedAfter,
        String devAiAccess
) {

    /** Four-argument form for account-status writers: the Dev AI copy is not part of their write. */
    public AccountStatusMirror(AccountStatus status, long version, Long revokedAfter, Long mcpRevokedAfter) {
        this(status, version, revokedAfter, mcpRevokedAfter, null);
    }

    /** True only for the exact value {@code GRANTED} (contract §3.10). */
    public boolean devAiGranted() {
        return "GRANTED".equals(devAiAccess);
    }
}
