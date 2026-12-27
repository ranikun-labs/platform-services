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
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Maps refresh-session storage to the framework-neutral token-session port.
 *
 * <p>Precondition for {@link #replaceForAccount}: the surrounding transaction must not have modified the account
 * entity before the call. The lock step refreshes that entity from the database, which would discard such pending
 * changes. Do not modify a {@code PlatformAccountEntity} earlier in the same transaction (94-04, D94-m02).
 */
@Component
@Transactional
public class TokenSessionJpaAdapter implements TokenSessionPort {

    private final RefreshTokenJpaRepository repository;
    private final PlatformAccountJpaRepository platformAccountRepository;
    private final EntityManager entityManager;

    public TokenSessionJpaAdapter(
            RefreshTokenJpaRepository repository,
            PlatformAccountJpaRepository platformAccountRepository,
            EntityManager entityManager
    ) {
        this.repository = repository;
        this.platformAccountRepository = platformAccountRepository;
        this.entityManager = entityManager;
    }

    @Override
    public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
        // The same row lock the status transition takes. The status is re-read under it, so a login that passed
        // its ACTIVE check before a block committed cannot store a session after the block (94-04).
        PlatformAccountEntity account = platformAccountRepository.findByIdForSessionReplacement(accountId)
                .orElseThrow(IdentityAccountNotFoundException::new);
        // A query does not refresh an entity this transaction already manages, so the status could be stale here.
        // Precondition: the transaction must not have modified this account entity before this call (see class Javadoc).
        // Re-read the row under the same lock to get the committed value (fix for 94-04).
        entityManager.refresh(account, LockModeType.PESSIMISTIC_WRITE);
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
        // 0행(이미 삭제됨)도 성공이다. 동시 로그아웃·회전과 겹쳐도 예외로 실패하지 않는다.
        repository.deleteSessionsForAccount(accountId);
    }

    @Override
    public void delete(RefreshSession session) {
        repository.findByRefreshToken(session.tokenValue()).ifPresent(repository::delete);
    }

    private RefreshSession toSession(RefreshTokenEntity entity) {
        return new RefreshSession(entity.getRefreshToken(), entity.getAccountId(), entity.getTokenExpiresAt());
    }
}
