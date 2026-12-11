package com.ranikunlabs.platform.identity.application.port.accountstatus;

import java.util.UUID;

/**
 * Audit record for Dev AI eligibility changes (contract §3.10, DEC-136). Every grant, revoke, and reconciler
 * revoke calls this once with the account id and the result. The record never contains a nonce, a binding
 * secret, or a token.
 */
public interface DevAiAuditPort {

    /**
     * @param operation one of GRANT, REVOKE, RECONCILE_REVOKE
     * @param outcome   the result name (for example COMPLETED, REFUSED, ALERT_MIRROR_NOT_GRANTED, FAILED)
     */
    void record(String operation, UUID accountId, String outcome);
}
