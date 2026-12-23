package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** O3: 서명 키를 못 읽으면 401이 아니라 503이다. 토큰 자체의 결함은 401이다. */
class DevAiConsentBearerFilterTest {

    @Test
    void keyLoadFailureIs503AndATokenDefectIs401() throws Exception {
        AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);
        RevokePendingPort revoke = mock(RevokePendingPort.class);

        DevAiAccessTokenVerifier brokenKey = new DevAiAccessTokenVerifier(
                () -> {
                    throw new IllegalStateException("secret could not be loaded");
                }, "iss", "aud", Clock.systemUTC());
        MockHttpServletResponse unavailable = run(new DevAiConsentBearerFilter(brokenKey, mirror, revoke), "Bearer some.jwt.value");
        assertThat(unavailable.getStatus()).isEqualTo(503);

        DevAiAccessTokenVerifier goodKey = new DevAiAccessTokenVerifier(() -> new byte[48], "iss", "aud", Clock.systemUTC());
        MockHttpServletResponse defective = run(new DevAiConsentBearerFilter(goodKey, mirror, revoke), "Bearer some.jwt.value");
        assertThat(defective.getStatus()).isEqualTo(401);
        verifyNoInteractions(mirror, revoke);
    }

    /** 계약 부록 P.6: 발급 시각이 폐기 시각과 같거나 이르면 401, 1초라도 뒤면 통과한다. 연결 해제는 mcpRevokedAfter를 보지 않는다. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            // revokedAfter, mcpRevokedAfter (발급 시각과의 차이, 초), 동의 경로, 연결 해제 경로
            "-,-,200,200",
            "-1,-1,200,200",
            "0,-,401,401",
            "1,-,401,401",
            "-,0,401,200",
            "-,1,401,200",
            "-1,0,401,200",
            "0,-1,401,401"})
    void tokenIssuedAtOrBeforeARevocationTimeIsUnauthenticated(Long revoked, Long mcpRevoked, int consent, int disconnect)
            throws Exception {
        UUID account = UUID.randomUUID();
        Instant issued = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 5,
                revoked == null ? null : issued.getEpochSecond() + revoked,
                mcpRevoked == null ? null : issued.getEpochSecond() + mcpRevoked, "GRANTED")));
        byte[] key = new byte[48];
        var verifier = new DevAiAccessTokenVerifier(() -> key, "iss", "aud", Clock.systemUTC());
        String bearer = "Bearer " + token(account, key).issuedAt(Date.from(issued)).compact();

        assertThat(run(new DevAiConsentBearerFilter(verifier, mirror, mock(RevokePendingPort.class)), bearer).getStatus())
                .isEqualTo(consent);
        assertThat(run(DevAiConsentBearerFilter.activeAccountOnly(verifier, null, mirror), bearer).getStatus()).isEqualTo(disconnect);
    }

    /** 만료 뒤 허용 오차(기본 10초)까지는 정상 이용자를 거부하지 않고, 넘으면 거부한다. */
    @ParameterizedTest
    @CsvSource({"0,200", "9999,200", "10000,200", "10001,401", "11000,401"})
    void anExpiredTokenIsAcceptedUpToTheClockTolerance(long millisAfterExpiry, int expected) throws Exception {
        UUID account = UUID.randomUUID();
        Instant expiry = Instant.ofEpochSecond(1_800_000_000L);
        byte[] key = new byte[48];
        AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED")));
        var verifier = new DevAiAccessTokenVerifier(() -> key, "iss", "aud",
                Clock.fixed(expiry.plusMillis(millisAfterExpiry), ZoneOffset.UTC), DevAiAuthProperties.DEFAULT_TOKEN_CLOCK_SKEW_SECONDS);
        String bearer = "Bearer " + token(account, key).issuedAt(Date.from(expiry.minusSeconds(600)))
                .expiration(Date.from(expiry)).compact();

        assertThat(run(new DevAiConsentBearerFilter(verifier, mirror, mock(RevokePendingPort.class)), bearer).getStatus())
                .isEqualTo(expected);
    }

    @Test
    void tokenWithoutAnIssueTimeIsUnauthenticated() throws Exception {
        byte[] key = new byte[48];
        AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);
        var verifier = new DevAiAccessTokenVerifier(() -> key, "iss", "aud", Clock.systemUTC());
        String bearer = "Bearer " + token(UUID.randomUUID(), key).compact();
        assertThat(run(DevAiConsentBearerFilter.activeAccountOnly(verifier, null, mirror), bearer).getStatus()).isEqualTo(401);
        verifyNoInteractions(mirror);
    }

    private static JwtBuilder token(UUID account, byte[] key) {
        return Jwts.builder().issuer("iss").audience().single("aud").subject(account.toString())
                .id(UUID.randomUUID().toString()).expiration(Date.from(Instant.now().plusSeconds(600)))
                .signWith(Keys.hmacShaKeyFor(key), Jwts.SIG.HS256);
    }

    private static MockHttpServletResponse run(DevAiConsentBearerFilter filter, String authorization) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/dev-ai/consent/token");
        request.addHeader("Authorization", authorization);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
