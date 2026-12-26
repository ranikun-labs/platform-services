package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RestoredWithdrawal;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;

import java.util.Optional;
import java.util.UUID;

/** Runs the operator status change and its read-only check inside the identity context. */
public interface StatusExecutor {

    /** Read-only: the account-status row, or empty when the account has no row. Writes nothing. */
    Optional<AccountStatusMirror> inspect(UUID accountId, TrustedDevTarget target);

    /**
     * The only write. Delegates to {@code AccountStatusCommandService.changeStatusByOperator}.
     *
     * @param restored set only when a withdrawal is applied again after a backup restore; otherwise null
     */
    OperatorStatusResult changeStatus(UUID accountId, OperatorStatusCommand command, String operator, String reason,
                                      Long expectedVersion, RestoredWithdrawal restored, TrustedDevTarget target);
}
