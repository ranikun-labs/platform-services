package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider;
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
 * Dev AI 전용 Access JWT 발급(DEC-164). 클레임은 iss·aud·sub(accountId)·jti(UUID)·iat·exp뿐이다. 수명은 정확히 1800초다.
 * 서명 알고리즘은 HS256으로 두었다. 최종값은 계약에 없다(UNKNOWN, 구현 PR이 정하고 계약 개정). kid는 규칙이 없어 싣지 않는다.
 * iss·aud는 설정 필수값이다(Owner 문자열 확인 전 활성화 금지). 이 토큰은 Refresh 폐기로 무효화되지 않고 만료까지 유효하다.
 */
public final class DevAiJwtAccessTokenIssuer implements DevAiAccessTokenPort {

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
    public IssuedDevAiAccessToken issue(UUID accountId) {
        Objects.requireNonNull(accountId);
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plusSeconds(LIFETIME_SECONDS);
        String token = Jwts.builder()
                .issuer(issuer)
                .audience().single(audience)
                .subject(accountId.toString())
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt))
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
