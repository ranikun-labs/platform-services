package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.token.JwtTokenProvider;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JwtTokenProviderTest {

    private static final String SECRET =
            "slice-c-test-secret-key-long-enough-for-hmac-signing-0123456789";
    private static final UUID ACCOUNT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID ORGANIZATION_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PUBLIC_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private Clock clock;
    private JwtTokenProvider provider;
    private SecretKey verificationKey;

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(Instant.parse("2099-01-01T00:00:00Z"), ZoneOffset.UTC);
        provider = new JwtTokenProvider(SECRET, Duration.ofMinutes(15).toMillis(),
                Duration.ofDays(14).toMillis(), clock);
        verificationKey = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void accessTokenPreservesCanonicalClaimsAndTtl() {
        String token = provider.generateAccessToken(ACCOUNT_ID, ORGANIZATION_ID, "MANAGER", PUBLIC_ID);
        Claims claims = parse(token);

        assertThat(claims.getSubject()).isEqualTo(ACCOUNT_ID.toString());
        assertThat(claims.get("organizationId", String.class)).isEqualTo(ORGANIZATION_ID.toString());
        assertThat(claims.get("role", String.class)).isEqualTo("MANAGER");
        assertThat(claims.get("publicId", String.class)).isEqualTo(PUBLIC_ID.toString());
        assertThat(claims.getId()).isNull();
        assertThat(claims.get("managerType")).isNull();
        assertThat(claims.getExpiration().getTime() - claims.getIssuedAt().getTime())
                .isEqualTo(Duration.ofMinutes(15).toMillis());
    }

    @Test
    void refreshTokenContainsOnlyAccountSubjectAndCanonicalTtl() {
        String token = provider.generateRefreshToken(ACCOUNT_ID);
        Claims claims = parse(token);

        assertThat(claims.getSubject()).isEqualTo(ACCOUNT_ID.toString());
        assertThat(claims.get("organizationId")).isNull();
        assertThat(claims.get("role")).isNull();
        assertThat(claims.get("publicId")).isNull();
        assertThat(claims.getId()).isNotBlank();
        assertThat(claims.getExpiration().getTime() - claims.getIssuedAt().getTime())
                .isEqualTo(Duration.ofDays(14).toMillis());
        assertThat(provider.getAccountIdFromToken(token)).isEqualTo(ACCOUNT_ID);
    }

    @Test
    void refreshTokensIssuedAtTheSameInstantHaveDistinctJtiValues() {
        String firstToken = provider.generateRefreshToken(ACCOUNT_ID);
        String secondToken = provider.generateRefreshToken(ACCOUNT_ID);
        Claims firstClaims = parse(firstToken);
        Claims secondClaims = parse(secondToken);

        assertThat(firstToken).isNotEqualTo(secondToken);
        assertThat(firstClaims.getId()).isNotBlank();
        assertThat(secondClaims.getId()).isNotBlank();
        assertThat(firstClaims.getId()).isNotEqualTo(secondClaims.getId());
        assertThat(firstClaims.getSubject()).isEqualTo(ACCOUNT_ID.toString());
        assertThat(secondClaims.getSubject()).isEqualTo(ACCOUNT_ID.toString());
        assertThat(firstClaims.getExpiration().getTime() - firstClaims.getIssuedAt().getTime())
                .isEqualTo(Duration.ofDays(14).toMillis());
        assertThat(secondClaims.getExpiration().getTime() - secondClaims.getIssuedAt().getTime())
                .isEqualTo(Duration.ofDays(14).toMillis());
        assertThat(provider.validateToken(firstToken)).isTrue();
        assertThat(provider.validateToken(secondToken)).isTrue();
        assertThat(provider.validateAccessToken(firstToken)).isFalse();
        assertThat(provider.validateAccessToken(secondToken)).isFalse();
    }

    @Test
    void validationAndRemainingValidityUseProviderClockAndSigningKey() {
        String token = provider.generateAccessToken(ACCOUNT_ID, ORGANIZATION_ID, "MANAGER", PUBLIC_ID);

        assertThat(provider.validateToken(token)).isTrue();
        assertThat(provider.validateAccessToken(token)).isTrue();
        assertThat(provider.validateToken(token + "tampered")).isFalse();
        assertThat(provider.getRemainingValidity(token)).isEqualTo(Duration.ofMinutes(15));
        assertThat(provider.getRefreshTokenExpiryDate())
                .isEqualTo(Instant.now(clock).plus(Duration.ofDays(14)).atOffset(ZoneOffset.UTC));
    }

    @Test
    void expiredSignedAccessTokenHasZeroRemainingValidityAndForgedTokenIsRejected() {
        Instant now = Instant.now();
        String expiredToken = Jwts.builder()
                .subject(ACCOUNT_ID.toString())
                .claim("organizationId", ORGANIZATION_ID.toString())
                .claim("role", "MANAGER")
                .claim("publicId", PUBLIC_ID.toString())
                .issuedAt(Date.from(now.minusSeconds(120)))
                .expiration(Date.from(now.minusSeconds(60)))
                .signWith(verificationKey)
                .compact();
        String forgedExpiredToken = Jwts.builder()
                .subject(ACCOUNT_ID.toString())
                .issuedAt(Date.from(now.minusSeconds(120)))
                .expiration(Date.from(now.minusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor("another-secret-with-enough-length-for-hs256-test".getBytes(StandardCharsets.UTF_8)))
                .compact();

        assertThat(provider.getRemainingValidity(expiredToken)).isEqualTo(Duration.ZERO);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.getRemainingValidity(forgedExpiredToken))
                .isInstanceOf(io.jsonwebtoken.security.SignatureException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.getRemainingValidity("not-a-jwt"))
                .isInstanceOf(io.jsonwebtoken.JwtException.class);
    }

    @Test
    void refreshTokenRemainsAuthenticButIsNotAnAccessCredential() {
        String token = provider.generateRefreshToken(ACCOUNT_ID);

        assertThat(provider.validateToken(token)).isTrue();
        assertThat(provider.validateAccessToken(token)).isFalse();
    }

    @Test
    void accessCredentialValidationRejectsMalformedTamperedAndExpiredTokens() {
        String accessToken = provider.generateAccessToken(ACCOUNT_ID, ORGANIZATION_ID, "MANAGER", PUBLIC_ID);
        Instant now = Instant.now();
        String expiredToken = Jwts.builder()
                .subject(ACCOUNT_ID.toString())
                .claim("organizationId", ORGANIZATION_ID.toString())
                .claim("role", "MANAGER")
                .claim("publicId", PUBLIC_ID.toString())
                .issuedAt(Date.from(now.minusSeconds(120)))
                .expiration(Date.from(now.minusSeconds(60)))
                .signWith(verificationKey)
                .compact();

        assertThat(provider.validateAccessToken("not-a-jwt")).isFalse();
        assertThat(provider.validateAccessToken(accessToken + "tampered")).isFalse();
        assertThat(provider.validateAccessToken(expiredToken)).isFalse();
    }

    @Test
    void accessCredentialValidationRejectsIncompleteAccessClaimShape() {
        Instant now = Instant.now();
        String incompleteToken = Jwts.builder()
                .subject(ACCOUNT_ID.toString())
                .issuedAt(Date.from(now.minusSeconds(1)))
                .expiration(Date.from(now.plus(Duration.ofMinutes(15))))
                .signWith(verificationKey)
                .compact();

        assertThat(provider.validateToken(incompleteToken)).isTrue();
        assertThat(provider.validateAccessToken(incompleteToken)).isFalse();
    }

    @Test
    void legacyRefreshTokenWithoutJtiRemainsValid() {
        Instant now = Instant.now();
        String legacyRefreshToken = Jwts.builder()
                .subject(ACCOUNT_ID.toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(Duration.ofDays(14))))
                .signWith(verificationKey)
                .compact();

        Claims claims = parse(legacyRefreshToken);

        assertThat(claims.getId()).isNull();
        assertThat(provider.validateToken(legacyRefreshToken)).isTrue();
        assertThat(provider.validateAccessToken(legacyRefreshToken)).isFalse();
    }

    private Claims parse(String token) {
        return Jwts.parser().verifyWith(verificationKey).build().parseSignedClaims(token).getPayload();
    }
}
