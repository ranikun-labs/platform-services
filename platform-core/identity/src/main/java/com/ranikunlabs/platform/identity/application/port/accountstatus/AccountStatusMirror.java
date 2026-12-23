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

    /**
     * 이 시각에 발급된 Access를 받는지(계약 부록 P.6). 발급 시각이 {@code revokedAfter} 이하이거나(같은 초 포함) 없으면 받지 않는다.
     * 여유는 폐기 시각을 쓸 때 이미 더하므로 여기서는 더하지 않는다.
     */
    public boolean acceptsAccessIssuedAt(Long issuedAt) {
        return issuedAt != null && isAfter(issuedAt, revokedAfter);
    }

    /** 새 연결의 동의에 쓰는 Access의 판정. {@link #acceptsAccessIssuedAt}에 더해 {@code mcpRevokedAfter}도 본다. */
    public boolean acceptsConsentAccessIssuedAt(Long issuedAt) {
        return acceptsAccessIssuedAt(issuedAt) && isAfter(issuedAt, mcpRevokedAfter);
    }

    private static boolean isAfter(long issuedAt, Long marker) {
        return marker == null || issuedAt > marker;
    }
}
