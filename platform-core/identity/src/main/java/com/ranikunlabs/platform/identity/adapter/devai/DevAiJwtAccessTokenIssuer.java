package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

/**
 * Dev AI 전용 Access JWT 발급(DEC-164). 클레임은 iss·aud·sub(accountId)·jti(UUID)·iat·exp와
 * 로그인 증거 login_at(최근 인증 시각, epoch 초)·login_interaction(연결 요청)이다. 증거가 없으면 싣지 않는다(부록 M.3). 수명은 정확히 1800초다.
 * 서명 알고리즘은 HS256으로 두었다. 최종값은 계약에 없다(UNKNOWN, 구현 PR이 정하고 계약 개정). kid는 규칙이 없어 싣지 않는다.
 * iss·aud는 설정 필수값이다(Owner 문자열 확인 전 활성화 금지). 이 토큰은 Refresh 폐기로 무효화되지 않고 만료까지 유효하다.
 */
public final class DevAiJwtAccessTokenIssuer implements DevAiAccessTokenPort {

    static final String LOGIN_AT = "login_at";
    static final String LOGIN_INTERACTION = "login_interaction";

    private final SigningKeyProvider keys;
    private final String issuer;
    private final String audience;
    private final Clock clock;

    public DevAiJwtAccessTokenIssuer(SigningKeyProvider keys, String issuer, String audience, Clock clock) {
        this.keys = Objects.requireNonNull(keys);
        if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank()) {
            throw new IllegalArgumentException("issuer and audience are required");
        }
        this.issuer = issuer;
        this.audience = audience;
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public void ensureReady() {
        key();
    }

    @Override
    public IssuedDevAiAccessToken issue(UUID accountId, LoginEvidence login) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(login);
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plusSeconds(LIFETIME_SECONDS);
        String token = Jwts.builder()
                .issuer(issuer)
                .audience().single(audience)
                .subject(accountId.toString())
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
                // 값이 null이면 클레임을 싣지 않는다.
                .claim(LOGIN_AT, login.authenticatedAt())
                .claim(LOGIN_INTERACTION, login.interactionUid())
                .signWith(key(), Jwts.SIG.HS256)
                .compact();
        return new IssuedDevAiAccessToken(token, expiresAt);
    }

    private SecretKey key() {
        byte[] bytes = keys.signingKey();
        try {
            return Keys.hmacShaKeyFor(bytes);
        } catch (RuntimeException weak) {
            throw new IllegalStateException("signing key is not usable", null);
        }
    }
}
