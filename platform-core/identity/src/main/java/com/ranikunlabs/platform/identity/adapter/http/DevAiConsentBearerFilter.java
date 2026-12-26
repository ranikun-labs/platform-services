package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessCheck;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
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

/**
 * store=dynamodb에서 동의 확인 경로(G4 발급·G2 확정)의 Bearer 인증. Dev AI Access JWT를 검증한 뒤(서명·alg·iss·aud·exp·sub·jti),
 * 서명만으로 통과시키지 않고 계정이 ACTIVE이고 devAiAccess가 GRANTED이며 미완료 회수 표식이 없는지 다시 확인한다(D3·D6).
 *
 * <p>응답: Bearer 없음·무효·jti 없음은 401 {@code UNAUTHENTICATED}, 계정 조건 미충족은 403 {@code DEV_AI_NOT_GRANTED}, 저장소 장애는
 * 503이다(통과시키지 않는다). 이 필터는 Dev AI 체인에만 붙고 기존 auth.enabled(Redis·JPA) 경로와 Gateway 블랙리스트는 건드리지 않는다.
 * 동의 토큰은 이 인증이 만든 jti에 묶인다(DEC-155). 판정은 {@link DevAiAccessCheck}가 하고 여기서는 응답만 만든다.
 */
final class DevAiConsentBearerFilter extends OncePerRequestFilter {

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

    private final DevAiAccessCheck access;

    DevAiConsentBearerFilter(DevAiAccessTokenVerifier verifier, AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending) {
        this(new DevAiAccessCheck(verifier, accountStatus, revokePending));
    }

    private DevAiConsentBearerFilter(DevAiAccessCheck access) {
        this.access = access;
    }

    /** 연결 해제 핸드오프용({@link DevAiAccessCheck#activeAccountOnly}). 새 연결을 여는 동의 경로는 이 필터를 쓰지 않는다. */
    static DevAiConsentBearerFilter activeAccountOnly(DevAiAccessTokenVerifier verifier, DevAiAccessTokenVerifier disconnectOnly,
                                                      AccountStatusMirrorPort accountStatus) {
        return new DevAiConsentBearerFilter(DevAiAccessCheck.activeAccountOnly(verifier, disconnectOnly, accountStatus));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // CORS preflight는 CorsFilter가 먼저 끝낸다. 여기서는 본 요청만 본다.
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        DevAiAccessTokenVerifier.Verified token;
        switch (access.check(request.getHeader("Authorization"))) {
            case DevAiAccessCheck.Allowed allowed -> token = allowed.token();
            case DevAiAccessCheck.Denied denied -> {
                switch (denied.reason()) {
                    case UNAUTHENTICATED -> reject(response, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED");
                    case NOT_GRANTED -> reject(response, HttpServletResponse.SC_FORBIDDEN, "DEV_AI_NOT_GRANTED");
                    case UNAVAILABLE -> reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "unavailable");
                }
                return;
            }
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
