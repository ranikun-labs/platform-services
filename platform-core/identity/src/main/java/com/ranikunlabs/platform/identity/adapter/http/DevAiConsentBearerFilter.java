package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * store=dynamodb에서 동의 확인 경로(G4 발급·G2 확정)의 Bearer 인증. Dev AI Access JWT를 검증한 뒤(서명·alg·iss·aud·exp·sub·jti),
 * 서명만으로 통과시키지 않고 계정이 ACTIVE이고 devAiAccess가 GRANTED이며 미완료 회수 표식이 없는지 다시 확인한다(D3·D6).
 *
 * <p>응답: Bearer 없음·무효·jti 없음은 401 {@code UNAUTHENTICATED}, 계정 조건 미충족은 403 {@code DEV_AI_NOT_GRANTED}, 저장소 장애는
 * 503이다(통과시키지 않는다). 이 필터는 Dev AI 체인에만 붙고 기존 auth.enabled(Redis·JPA) 경로와 Gateway 블랙리스트는 건드리지 않는다.
 * 동의 토큰은 이 인증이 만든 jti에 묶인다(DEC-155).
 */
final class DevAiConsentBearerFilter extends OncePerRequestFilter {

    private static final String PREFIX = "Bearer ";

    /** 검증된 요청의 인증 정보. name은 accountId, details는 jti다. 자격 증명(JWT 원문)은 보관하지 않는다. */
    static final class DevAiConsentAuthentication extends AbstractAuthenticationToken {
        private final String accountId;
        private final String jti;
        private final LoginEvidence login;
        private final long issuedAt;

        DevAiConsentAuthentication(String accountId, String jti, LoginEvidence login, long issuedAt) {
            super(List.of());
            this.accountId = accountId;
            this.jti = jti;
            this.login = login;
            this.issuedAt = issuedAt;
            setAuthenticated(true);
        }

        String jti() {
            return jti;
        }

        @Override
        public Object getCredentials() {
            return "";
        }

        @Override
        public Object getPrincipal() {
            return accountId;
        }

        @Override
        public String getName() {
            return accountId;
        }
    }

    /** 이 필터가 검증한 Access의 로그인 증거. 다른 인증(제품 Bearer)에는 서버가 기록한 증거가 없으므로 NONE이고 동의에서 거부된다. */
    static LoginEvidence loginOf(Authentication authentication) {
        return authentication instanceof DevAiConsentAuthentication devAi ? devAi.login : LoginEvidence.NONE;
    }

    /** 이 필터가 검증한 Access의 발급 시각(iat, epoch 초). 다른 인증에는 없으므로 null이고 동의 확정에서 거부된다. */
    static Long issuedAtOf(Authentication authentication) {
        return authentication instanceof DevAiConsentAuthentication devAi ? devAi.issuedAt : null;
    }

    private final DevAiAccessTokenVerifier verifier;
    /** 연결 해제 전용 Access 검증기(부록 O.5). 해제 경로에서만 있고, 그 밖에는 null이라 해제 전용 Access를 받지 않는다. */
    private final DevAiAccessTokenVerifier disconnectOnly;
    private final AccountStatusMirrorPort accountStatus;
    private final RevokePendingPort revokePending;

    DevAiConsentBearerFilter(DevAiAccessTokenVerifier verifier, AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending) {
        this.verifier = Objects.requireNonNull(verifier);
        this.disconnectOnly = null;
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.revokePending = Objects.requireNonNull(revokePending);
    }

    private DevAiConsentBearerFilter(DevAiAccessTokenVerifier verifier, DevAiAccessTokenVerifier disconnectOnly,
                                     AccountStatusMirrorPort accountStatus) {
        this.verifier = Objects.requireNonNull(verifier);
        this.disconnectOnly = disconnectOnly;
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.revokePending = null;
    }

    /**
     * 연결 해제 핸드오프용: 토큰이 유효하고 계정이 ACTIVE이면 통과한다. 자격(devAiAccess)이 REVOKED이거나 회수 표식이 열려 있어도
     * 막지 않는다. 권한이 회수된 계정이 자기 연결을 끊고 기존 권한을 폐기하는 길을 닫으면 안 되기 때문이다.
     * (SUSPENDED 같은 비ACTIVE 계정은 여전히 거부한다.) 새 연결을 여는 동의 경로는 이 필터를 쓰지 않는다.
     */
    static DevAiConsentBearerFilter activeAccountOnly(DevAiAccessTokenVerifier verifier, DevAiAccessTokenVerifier disconnectOnly,
                                                      AccountStatusMirrorPort accountStatus) {
        return new DevAiConsentBearerFilter(verifier, disconnectOnly, accountStatus);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // CORS preflight는 CorsFilter가 먼저 끝낸다. 여기서는 본 요청만 본다.
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(PREFIX)) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED");
            return;
        }
        Optional<DevAiAccessTokenVerifier.Verified> verified;
        try {
            verified = verifier.verify(header.substring(PREFIX.length()));
            if (verified.isEmpty() && disconnectOnly != null) {
                verified = disconnectOnly.verify(header.substring(PREFIX.length()));
            }
        } catch (DevAiAccessTokenVerifier.KeyUnavailableException keyFailure) {
            // 서명 키를 못 읽는 것은 토큰 결함이 아니다. 통과시키지 않고 503으로 구분한다.
            reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "unavailable");
            return;
        }
        if (verified.isEmpty()) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED");
            return;
        }
        DevAiAccessTokenVerifier.Verified token = verified.get();
        try {
            Optional<AccountStatusMirror> stored = accountStatus.read(token.accountId());
            boolean active = stored.isPresent() && stored.get().status() == AccountStatus.ACTIVE;
            boolean eligible = revokePending == null
                    ? active
                    : active && stored.get().devAiGranted() && !revokePending.isOpen(token.accountId());
            if (!eligible) {
                reject(response, HttpServletResponse.SC_FORBIDDEN, "DEV_AI_NOT_GRANTED");
                return;
            }
            // 계약 부록 P.6: 발급 시각이 폐기 시각 이하이면 거부한다. 연결 해제는 자격이 회수된 이용자도 쓰므로 revokedAfter만 본다.
            boolean accepted = revokePending == null
                    ? stored.get().acceptsAccessIssuedAt(token.issuedAt())
                    : stored.get().acceptsConsentAccessIssuedAt(token.issuedAt());
            if (!accepted) {
                reject(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED");
                return;
            }
        } catch (AccountStatusStoreException unavailable) {
            reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "unavailable");
            return;
        }
        SecurityContextHolder.getContext().setAuthentication(new DevAiConsentAuthentication(
                token.accountId().toString(), token.jti(), token.login(), token.issuedAt()));
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        response.getOutputStream().write(("{\"error\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8));
    }
}
