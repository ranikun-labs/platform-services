package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.RefreshTokenJpaRepository;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A login that passed its ACTIVE check before a block committed must not store a session. The status is re-read
 * under the same account row lock that the block takes (contract §3.5, 94-04).
 */
class TokenSessionReplaceStatusRecheckTest {

    private final UUID accountId = UUID.randomUUID();
    private final RefreshTokenJpaRepository refreshTokens = mock(RefreshTokenJpaRepository.class);
    private final PlatformAccountJpaRepository accounts = mock(PlatformAccountJpaRepository.class);
    private final TokenSessionJpaAdapter adapter =
            new TokenSessionJpaAdapter(refreshTokens, accounts, mock(jakarta.persistence.EntityManager.class));
    private final OffsetDateTime expiry = OffsetDateTime.parse("2030-01-01T00:00:00Z");

    @Test
    void blockedAccountAtReplaceTimeStoresNoSessionAndRefusesWithLoginRefusal() {
        PlatformAccountEntity account = mock(PlatformAccountEntity.class);
        when(account.getStatus()).thenReturn(AccountStatus.SUSPENDED);
        when(accounts.findByIdForSessionReplacement(accountId)).thenReturn(Optional.of(account));

        assertThatThrownBy(() -> adapter.replaceForAccount(accountId, "refresh-token", expiry))
                .isInstanceOf(InvalidCredentialsException.class);
        verify(refreshTokens, never()).save(any());
        verify(refreshTokens, never()).findByAccountId(accountId);
    }

    @Test
    void activeAccountAtReplaceTimeStoresTheSession() {
        PlatformAccountEntity account = mock(PlatformAccountEntity.class);
        when(account.getStatus()).thenReturn(AccountStatus.ACTIVE);
        when(accounts.findByIdForSessionReplacement(accountId)).thenReturn(Optional.of(account));
        when(refreshTokens.findByAccountId(accountId)).thenReturn(Optional.empty());

        adapter.replaceForAccount(accountId, "refresh-token", expiry);

        verify(refreshTokens).save(any());
    }
}
