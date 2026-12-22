package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort;
import com.ranikunlabs.platform.identity.application.port.devai.DisconnectAccessPort;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

/**
 * 연결 해제 전용 Access(부록 O.5). 서명 키와 iss는 일반 Access와 같고 aud가 다르다. aud가 곧 권한 범위이므로 일반 aud와 같을 수 없다.
 * 이 aud를 받아들이는 곳은 연결 해제 핸드오프 경로 하나뿐이다.
 */
public final class DevAiDisconnectAccessIssuer implements DisconnectAccessPort {

    private final SigningKeyProvider keys;
    private final String issuer;
    private final String audience;
    private final Clock clock;

    public DevAiDisconnectAccessIssuer(SigningKeyProvider keys, String issuer, String audience, String generalAudience, Clock clock) {
        this.keys = Objects.requireNonNull(keys);
        this.issuer = Objects.requireNonNull(issuer);
        this.clock = Objects.requireNonNull(clock);
        if (audience == null || audience.isBlank() || audience.equals(generalAudience)) {
            throw new IllegalStateException("the disconnect-only audience is required and must differ from the general audience");
        }
        this.audience = audience;
    }

    @Override
    public IssuedDevAiAccessToken issue(UUID accountId, long loginCompletedAt, Instant notAfter) {
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant lifetime = issuedAt.plusSeconds(DevAiAccessTokenPort.LIFETIME_SECONDS);
        Instant expiresAt = lifetime.isBefore(notAfter) ? lifetime : notAfter;
        String token = Jwts.builder()
                .issuer(issuer).audience().single(audience)
                .subject(accountId.toString()).id(UUID.randomUUID().toString())
                .issuedAt(Date.from(issuedAt)).expiration(Date.from(expiresAt))
                .claim(DevAiJwtAccessTokenIssuer.LOGIN_METHOD, LoginEvidence.GOOGLE)
                .claim(DevAiJwtAccessTokenIssuer.LOGIN_COMPLETED_AT, loginCompletedAt)
                .signWith(Keys.hmacShaKeyFor(keys.signingKey()), Jwts.SIG.HS256).compact();
        return new IssuedDevAiAccessToken(token, expiresAt);
    }
}
