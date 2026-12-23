package com.ranikunlabs.platform.identity.application;

import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.AuthTokenBundle;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityClaims;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityProjectionPort;
import com.ranikunlabs.platform.identity.application.port.CredentialCheckpoint;
import com.ranikunlabs.platform.identity.application.port.CredentialCheckpointPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.RefreshSessionGoneException;
import com.ranikunlabs.platform.identity.application.port.TokenBlacklistPort;
import com.ranikunlabs.platform.identity.application.port.TokenLifecycleException;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** Behavior-preserving Identity authentication, refresh, and logout orchestration. */
@Transactional(readOnly = true)
public class AuthServiceImpl implements AuthService {

    private final CredentialPort credentialPort;
    private final CRMIdentityProjectionPort crmIdentityProjectionPort;
    private final TokenSessionPort tokenSessionPort;
    private final TokenProviderPort tokenProvider;
    private final TokenBlacklistPort tokenBlacklistPort;
    private final AccountStatusPort accountStatusPort;
    private final Clock clock;
    private final AuthTokenIssuanceService tokenIssuanceService;
    private final Optional<CredentialCheckpointPort> credentialCheckpoints;

    @Autowired
    public AuthServiceImpl(
            CredentialPort credentialPort,
            CRMIdentityProjectionPort crmIdentityProjectionPort,
            TokenSessionPort tokenSessionPort,
            TokenProviderPort tokenProvider,
            TokenBlacklistPort tokenBlacklistPort,
            AccountStatusPort accountStatusPort,
            Clock clock,
            AuthTokenIssuanceService tokenIssuanceService,
            Optional<CredentialCheckpointPort> credentialCheckpoints
    ) {
        this.credentialPort = credentialPort;
        this.crmIdentityProjectionPort = crmIdentityProjectionPort;
        this.tokenSessionPort = tokenSessionPort;
        this.tokenProvider = tokenProvider;
        this.tokenBlacklistPort = tokenBlacklistPort;
        this.accountStatusPort = accountStatusPort;
        this.clock = clock;
        this.tokenIssuanceService = tokenIssuanceService;
        this.credentialCheckpoints = credentialCheckpoints;
    }

    @Override
    @Transactional
    public AuthTokenBundle login(String loginId, String password) {
        // 비밀번호 확인보다 먼저 읽는다. 그래야 확인 뒤에 바뀐 자격증명을 세션 저장이 알아챈다.
        CredentialCheckpoint checkpoint = credentialCheckpoints.map(port -> port.read(loginId)).orElse(null);
        AuthenticatedIdentity identity = credentialPort.authenticate(loginId, password);
        CRMIdentityClaims claims = crmIdentityProjectionPort.getIdentityClaims(identity.accountId());
        CRMIdentityClaimsPolicy.requireEligible(claims);
        return tokenIssuanceService.issue(identity.accountId(), claims, checkpoint);
    }

    @Override
    @Transactional
    public AuthTokenBundle refreshToken(String rawRefreshToken) {
        if (!tokenProvider.validateToken(rawRefreshToken)) {
            throw invalidRefreshToken();
        }

        UUID accountId;
        try {
            accountId = tokenProvider.getAccountIdFromToken(rawRefreshToken);
        } catch (IllegalArgumentException exception) {
            throw invalidRefreshToken();
        }

        RefreshSession session = tokenSessionPort.findByToken(rawRefreshToken)
                .orElseThrow(() -> new TokenLifecycleException(
                        TokenLifecycleException.Reason.REFRESH_TOKEN_NOT_FOUND));

        if (OffsetDateTime.now(clock).isAfter(session.expiresAt())) {
            tokenSessionPort.delete(session);
            throw new TokenLifecycleException(TokenLifecycleException.Reason.REFRESH_TOKEN_EXPIRED);
        }

        if (!session.accountId().equals(accountId) || !isActive(accountId)) {
            throw invalidRefreshToken();
        }

        CRMIdentityClaims claims = crmIdentityProjectionPort.getIdentityClaims(accountId);
        CRMIdentityClaimsPolicy.requireEligible(claims);
        try {
            return tokenIssuanceService.rotate(session, claims);
        } catch (RefreshSessionGoneException gone) {
            // 찾은 뒤에 회전·회수·폐기됐다. 저장소 장애는 여기에 오지 않는다.
            throw invalidRefreshToken();
        }
    }

    @Override
    @Transactional
    public void logout(UUID accountId, String accessToken) {
        var ttl = tokenProvider.getRemainingValidity(accessToken);
        tokenBlacklistPort.addToBlacklist(accessToken, ttl);
        // Preserve the source ordering: blacklist write must succeed before session deletion.
        tokenSessionPort.deleteForAccount(accountId);
    }

    private boolean isActive(UUID accountId) {
        return accountStatusPort.findStatus(accountId)
                .map(AccountStatus.ACTIVE::equals)
                .orElse(false);
    }

    private TokenLifecycleException invalidRefreshToken() {
        return new TokenLifecycleException(TokenLifecycleException.Reason.INVALID_REFRESH_TOKEN);
    }
}
