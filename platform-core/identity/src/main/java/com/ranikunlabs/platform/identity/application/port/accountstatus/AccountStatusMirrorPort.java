package com.ranikunlabs.platform.identity.application.port.accountstatus;

import java.util.Optional;
import java.util.UUID;

/**
 * Write and read port for the DynamoDB {@code account-status} mirror.
 *
 * <p>Reads are strongly consistent. Conditional writers return {@code false} when the condition does
 * not hold, and throw {@link AccountStatusStoreException} for storage failures. Nothing here ever
 * writes a TTL attribute.
 */
public interface AccountStatusMirrorPort {

    Optional<AccountStatusMirror> read(UUID accountId);

    /** Conditional create ({@code attribute_not_exists(accountId)}). */
    boolean createIfAbsent(UUID accountId, AccountStatusMirror next);

    /**
     * Single-item conditional update: the stored {@code version} and both markers must still equal
     * {@code expected} (absent markers match {@code attribute_not_exists}).
     */
    boolean replaceIfUnchanged(UUID accountId, AccountStatusMirror expected, AccountStatusMirror next);

    /**
     * Unblock write: sets {@code ACTIVE} and {@code version = expectedVersion} only when the stored
     * status is {@code SUSPENDED} and the stored version is at most {@code expectedVersion}. Markers
     * are never touched.
     */
    boolean activateIfSuspended(UUID accountId, long readVersion, long nextVersion);

    /**
     * Dev AI eligibility write (contract §3.10 I2). Only {@code devAiAccess} and {@code version} change,
     * plus {@code mcpRevokedAfter} when {@code nextMcpRevokedAfter} is not {@code null}. The condition is
     * that the stored {@code version}, {@code accountStatus}, and both markers still equal {@code expected}.
     * {@code accountStatus} and {@code revokedAfter} are never written.
     */
    boolean replaceDevAiIfUnchanged(
            UUID accountId,
            AccountStatusMirror expected,
            String nextDevAiAccess,
            long nextVersion,
            Long nextMcpRevokedAfter
    );
}
