package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;

import java.util.Optional;
import java.util.UUID;

/** Runs the operator revoke path and the read-only status check inside the identity context. */
public interface RevokeExecutor {

    /** Read-only: the account-status row, or empty when the account has no row. Writes nothing. */
    Optional<AccountStatusMirror> inspect(UUID accountId, TrustedDevTarget target);

    /** The only write. Delegates to {@code AccountStatusCommandService.revokeDevAiByOperator}. */
    OperatorRevokeResult revoke(UUID accountId, String operator, String reason, TrustedDevTarget target);
}
