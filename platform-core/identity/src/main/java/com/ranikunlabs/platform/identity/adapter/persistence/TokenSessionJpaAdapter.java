package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.entity.RefreshTokenEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.RefreshTokenJpaRepository;
import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Maps refresh-session storage to the framework-neutral token-session port. */
@Component
@Transactional
public class TokenSessionJpaAdapter implements TokenSessionPort {

    private final RefreshTokenJpaRepository repository;
    private final PlatformAccountJpaRepository platformAccountRepository;

    public TokenSessionJpaAdapter(
            RefreshTokenJpaRepository repository,
            PlatformAccountJpaRepository platformAccountRepository
    ) {
        this.repository = repository;
        this.platformAccountRepository = platformAccountRepository;
    }

    @Override
    public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
        // The same row lock the status transition takes. The status is re-read under it, so a login that passed
        // its ACTIVE check before a block committed cannot store a session after the block (94-04).
        PlatformAccountEntity account = platformAccountRepository.findByIdForSessionReplacement(accountId)
                .orElseThrow(IdentityAccountNotFoundException::new);
        if (account.getStatus() != AccountStatus.ACTIVE) {
            // Same refusal the credential check uses, so the response does not depend on the path.
            throw new InvalidCredentialsException();
        }

        repository.findByAccountId(accountId)
                .ifPresentOrElse(
                        existing -> existing.updateToken(newToken, expiresAt),
                        () -> repository.save(RefreshTokenEntity.create(newToken, accountId, expiresAt))
                );
        repository.flush();
    }

    @Override
    public Optional<RefreshSession> findByToken(String rawToken) {
        return repository.findByRefreshTokenForUpdate(rawToken).map(this::toSession);
    }

    @Override
    public void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt) {
        RefreshTokenEntity entity = repository.findByRefreshTokenForUpdate(session.tokenValue())
                .orElseThrow(() -> new IllegalStateException(
                        "Refresh session rotation target is no longer available"));
        entity.updateToken(newToken, newExpiresAt);
        repository.flush();
    }

    @Override
    public void deleteForAccount(UUID accountId) {
        repository.deleteByAccountId(accountId);
    }

    @Override
    public void delete(RefreshSession session) {
        repository.findByRefreshToken(session.tokenValue()).ifPresent(repository::delete);
    }

    private RefreshSession toSession(RefreshTokenEntity entity) {
        return new RefreshSession(entity.getRefreshToken(), entity.getAccountId(), entity.getTokenExpiresAt());
    }
}
