package com.ranikunlabs.platform.identity.application;

import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.AuthTokenBundle;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityClaims;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityProjectionPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.LogoutIncompleteException;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenBlacklistPort;
import com.ranikunlabs.platform.identity.application.port.TokenLifecycleException;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Behavior-preserving Identity authentication, refresh, and logout orchestration. */
@Transactional(readOnly = true)
public class AuthServiceImpl implements AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthServiceImpl.class);

    private final CredentialPort credentialPort;
    private final CRMIdentityProjectionPort crmIdentityProjectionPort;
    private final TokenSessionPort tokenSessionPort;
    private final TokenProviderPort tokenProvider;
    private final TokenBlacklistPort tokenBlacklistPort;
    private final AccountStatusPort accountStatusPort;
    private final Clock clock;
    private final AuthTokenIssuanceService tokenIssuanceService;

    @Autowired
    public AuthServiceImpl(
            CredentialPort credentialPort,
            CRMIdentityProjectionPort crmIdentityProjectionPort,
            TokenSessionPort tokenSessionPort,
            TokenProviderPort tokenProvider,
            TokenBlacklistPort tokenBlacklistPort,
            AccountStatusPort accountStatusPort,
            Clock clock,
            AuthTokenIssuanceService tokenIssuanceService
    ) {
        this.credentialPort = credentialPort;
        this.crmIdentityProjectionPort = crmIdentityProjectionPort;
        this.tokenSessionPort = tokenSessionPort;
        this.tokenProvider = tokenProvider;
        this.tokenBlacklistPort = tokenBlacklistPort;
        this.accountStatusPort = accountStatusPort;
        this.clock = clock;
        this.tokenIssuanceService = tokenIssuanceService;
    }

    @Override
    @Transactional
    public AuthTokenBundle login(String loginId, String password) {
        AuthenticatedIdentity identity = credentialPort.authenticate(loginId, password);
        CRMIdentityClaims claims = crmIdentityProjectionPort.getIdentityClaims(identity.accountId());
        CRMIdentityClaimsPolicy.requireEligible(claims);
        return tokenIssuanceService.issue(identity.accountId(), claims);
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
        return tokenIssuanceService.rotate(session, claims);
    }

    /**
     * 로그아웃 순서(auth 계약 §9.2): 세션 폐기 확정 → 현재 access token 차단 → 두 단계가 모두 성공할 때만 성공.
     *
     * <p>{@code NOT_SUPPORTED}: 바깥 readOnly 트랜잭션에 묶이면 세션 삭제가 메서드 끝에서야 커밋되어, 차단이 커밋 전에 실행된다.
     * 상위 트랜잭션을 두지 않고 {@code TokenSessionJpaAdapter} 의 자체 트랜잭션이 {@code deleteForAccount} 리턴 전에 커밋하게 한다.
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void logout(UUID accountId, String accessToken) {
        // 부수효과 없는 단계: 서명 검증과 남은 수명 계산. 서명이 틀리면 아무것도 폐기하지 않고 실패한다.
        Duration remaining = tokenProvider.getRemainingValidity(accessToken);

        try {
            tokenSessionPort.deleteForAccount(accountId);
        } catch (RuntimeException exception) {
            log.warn("Logout incomplete: stage={}", LogoutIncompleteException.Stage.SESSION_REVOCATION);
            throw new LogoutIncompleteException(LogoutIncompleteException.Stage.SESSION_REVOCATION, exception);
        }

        // 서명이 맞고 만료된 토큰(remaining 0)은 차단할 것이 없다. 세션 폐기만으로 성공이다.
        if (remaining.isZero()) {
            return;
        }
        try {
            tokenBlacklistPort.addToBlacklist(accessToken, remaining);
        } catch (RuntimeException exception) {
            log.warn("Logout incomplete: stage={}", LogoutIncompleteException.Stage.TOKEN_BLACKLIST);
            throw new LogoutIncompleteException(LogoutIncompleteException.Stage.TOKEN_BLACKLIST, exception);
        }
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
