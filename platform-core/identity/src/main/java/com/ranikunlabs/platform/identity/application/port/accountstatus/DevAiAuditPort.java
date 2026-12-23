package com.ranikunlabs.platform.identity.application.port.accountstatus;

import java.util.UUID;

/**
 * Audit record for Dev AI eligibility changes (contract §3.10, DEC-136). Every grant, revoke, and reconciler
 * revoke calls this once with the account id and the result. The record never contains a nonce, a binding
 * secret, or a token.
 */
public interface DevAiAuditPort {

    /**
     * @param operation one of GRANT, REVOKE, RECONCILE_REVOKE, SUSPEND, UNSUSPEND, WITHDRAW, WITHDRAW_RESTORED
     * @param outcome   the result name (for example COMPLETED, REFUSED, REFUSED_MIRROR_ONLY_GRANTED, ALERT_MIRROR_NOT_GRANTED, FAILED,
     *                  DENIED_PRINCIPAL)
     * @param operator  the verified operator principal (an AWS ARN), or {@code null} when the call has no
     *                  operator (service-side revoke and reconciliation)
     */
    void record(String operation, UUID accountId, String outcome, String operator);
}
