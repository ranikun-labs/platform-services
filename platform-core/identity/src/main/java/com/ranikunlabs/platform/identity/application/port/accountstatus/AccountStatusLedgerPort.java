package com.ranikunlabs.platform.identity.application.port.accountstatus;

import java.util.UUID;
import java.util.function.Function;

/**
 * Aurora-side source of truth for account status, with per-account serialization.
 *
 * <p>The work runs while the account row is locked, inside one database transaction. The transaction
 * commits when the work returns normally and rolls back when it throws (contract §3.5).
 */
public interface AccountStatusLedgerPort {

    /**
     * @throws AccountStatusNotFoundException when no account row exists (the work is not run)
     */
    <T> T withLockedAccount(UUID accountId, Function<LockedAccountStatus, T> work);
}
