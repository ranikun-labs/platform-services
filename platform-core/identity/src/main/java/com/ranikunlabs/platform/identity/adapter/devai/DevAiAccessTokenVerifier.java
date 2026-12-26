package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Dev AI Access JWT 검증(동의 확인 G4·G2 경로 전용). 발급기({@link DevAiJwtAccessTokenIssuer})와 같은 서명 키 공급자를 쓴다.
 *
 * <p>규칙: 알고리즘은 HS256 하나로 고정한다(헤더 alg가 다르면 거부, unsecured·다른 HS 계열도 거부). 필수 클레임은 iss·aud·iat·exp·sub·jti이고
 * iss·aud는 설정과 정확히 같아야 한다. sub는 UUID, jti는 소문자 표준 UUID 36자다(계약 §10.2 jti 규칙). 시계 오차 허용은
 * {@link #MAX_CLOCK_SKEW_SECONDS}초 상한이다. 서명이 맞아도 호출자는 계정 상태(ACTIVE·GRANTED·회수 표식)를 다시 확인해야 한다.
 *
 * <p>HS256 Trade-off: 검증하는 쪽도 서명 키를 갖게 되어 토큰을 발급할 수도 있다. 이 키는 Identity 안에서만 쓴다.
 * 실패 이유는 호출자에게 구분해 주지 않는다(빈 결과). 토큰·키 값은 로그나 예외에 싣지 않는다.
 */
public final class DevAiAccessTokenVerifier {

    /** 시계 오차 허용 상한(초). */
    public static final long MAX_CLOCK_SKEW_SECONDS = 30;
    private static final Pattern JTI = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    /** 서명 키를 읽거나 쓸 수 없다(토큰 문제가 아님). */
    public static final class KeyUnavailableException extends RuntimeException {
        KeyUnavailableException() {
            super("signing key is unavailable", null, false, false);
        }
    }

    /** 검증을 통과한 토큰의 계정, jti, 발급 시각(epoch 초), 로그인 증거. 증거가 없거나 형식이 틀리면 그 값만 비운다(토큰 자체는 유효하다). */
    public record Verified(UUID accountId, String jti, long issuedAt, LoginEvidence login) {
    }

    private final SigningKeyProvider keys;
    private final String issuer;
    private final String audience;
    private final Clock clock;
    private final long clockSkewSeconds;

    public DevAiAccessTokenVerifier(SigningKeyProvider keys, String issuer, String audience, Clock clock) {
        this(keys, issuer, audience, clock, MAX_CLOCK_SKEW_SECONDS);
    }

    /** @param clockSkewSeconds 0 이상 {@link #MAX_CLOCK_SKEW_SECONDS} 이하(설정으로 줄일 수만 있다) */
    public DevAiAccessTokenVerifier(SigningKeyProvider keys, String issuer, String audience, Clock clock, long clockSkewSeconds) {
        if (clockSkewSeconds < 0 || clockSkewSeconds > MAX_CLOCK_SKEW_SECONDS) {
            throw new IllegalArgumentException("clock skew must be between 0 and " + MAX_CLOCK_SKEW_SECONDS);
        }
        this.clockSkewSeconds = clockSkewSeconds;
        this.keys = Objects.requireNonNull(keys);
        if (issuer == null || issuer.isBlank() || audience == null || audience.isBlank()) {
            throw new IllegalArgumentException("issuer and audience are required");
        }
        this.issuer = issuer;
        this.audience = audience;
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * @return 검증된 토큰, 토큰 결함이면 비어 있다
     * @throws KeyUnavailableException 서명 키를 읽을 수 없을 때(통과시키지 않는다. 호출자는 503으로 매핑한다)
     */
    public Optional<Verified> verify(String compactJwt) {
        if (compactJwt == null || compactJwt.isBlank() || compactJwt.length() > 4096) {
            return Optional.empty();
        }
        SecretKey key;
        try {
            key = Keys.hmacShaKeyFor(keys.signingKey());
        } catch (RuntimeException keyFailure) {
            // 토큰 결함이 아니라 서버 쪽 키 문제다. 호출자가 401과 구분해 503으로 낼 수 있게 따로 던진다(원인 메시지는 싣지 않는다).
            throw new KeyUnavailableException();
        }
        try {
            Jws<Claims> jws = Jwts.parser()
                    .verifyWith(key)
                    .clock(() -> Date.from(clock.instant()))
                    .clockSkewSeconds(clockSkewSeconds)
                    .requireIssuer(issuer)
                    .requireAudience(audience)
                    .build()
                    .parseSignedClaims(compactJwt);
            if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            Claims claims = jws.getPayload();
            if (claims.getExpiration() == null || claims.getIssuedAt() == null
                    || claims.getSubject() == null || claims.getId() == null) {
                return Optional.empty();
            }
            if (!JTI.matcher(claims.getId()).matches()) {
                return Optional.empty();
            }
            return Optional.of(new Verified(UUID.fromString(claims.getSubject()), claims.getId(),
                    claims.getIssuedAt().toInstant().getEpochSecond(), login(claims)));
        } catch (JwtException | IllegalArgumentException | IllegalStateException invalid) {
            return Optional.empty();
        }
    }

    /** 이전 Access에는 이 클레임이 없다. 형식이 다르면 없는 것으로 보고, 연결 동의 판정이 거부한다. */
    private static LoginEvidence login(Claims claims) {
        return new LoginEvidence(text(claims, DevAiJwtAccessTokenIssuer.LOGIN_METHOD), seconds(claims, DevAiJwtAccessTokenIssuer.LOGIN_AT),
                text(claims, DevAiJwtAccessTokenIssuer.LOGIN_INTERACTION), text(claims, DevAiJwtAccessTokenIssuer.LOGIN_REF),
                seconds(claims, DevAiJwtAccessTokenIssuer.LOGIN_COMPLETED_AT));
    }

    private static String text(Claims claims, String name) {
        return claims.get(name) instanceof String value ? value : null;
    }

    private static Long seconds(Claims claims, String name) {
        Object value = claims.get(name);
        return value instanceof Integer || value instanceof Long ? (Long) ((Number) value).longValue() : null;
    }
}
