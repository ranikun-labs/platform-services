package com.ranikunlabs.platform.identity.application.port.handoff;

/**
 * Write-only port for the one-time Identity Bridge handoff (contract §10.3, §17.2.b). Core never reads or
 * consumes these records. The OAuth Lambda consumes them.
 */
public interface IdentityHandoffStorePort {

    /**
     * Stores the record only if no item with the same {@code nonceHash} exists.
     *
     * @return {@code false} when the condition failed (the hash already exists)
     * @throws com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException on storage failure
     */
    boolean putIfAbsent(HandoffRecord record);
}
