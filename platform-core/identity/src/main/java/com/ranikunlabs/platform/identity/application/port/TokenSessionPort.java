package com.ranikunlabs.platform.identity.application.port;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Boundary for storing, rotating, and deleting refresh-token sessions. */
public interface TokenSessionPort {

    void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt);

    /**
     * Password login: also requires the credential read before the password check to be unchanged. A store without a
     * {@link CredentialCheckpointPort} never receives this call and keeps the unconditional replacement.
     */
    default void replaceForPasswordLogin(
            UUID accountId, String newToken, OffsetDateTime expiresAt, CredentialCheckpoint checkpoint) {
        throw new UnsupportedOperationException("this session store does not check credential versions");
    }

    Optional<RefreshSession> findByToken(String rawToken);

    void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt);

    void deleteForAccount(UUID accountId);

    void delete(RefreshSession session);
}
