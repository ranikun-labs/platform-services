package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 동의 확정은 서비스가 읽은 상태로도 Access의 발급 시각을 판정한다(계약 부록 P.6). 필터와 서비스를 실제 순서로 잇는다. */
class ConsentAccessIssueTimeTest {

    private static final long NOW = 1_800_000_000L;
    private static final long ISSUED = NOW - 5;
    private static final byte[] KEY = new byte[48];

    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final UUID account = UUID.randomUUID();
    private final ArrayDeque<AccountStatusMirror> reads = new ArrayDeque<>();
    private final AccountStatusMirrorPort mirror =
            mock(AccountStatusMirrorPort.class, invocation -> Optional.of(reads.remove()));
    private final List<HandoffRecord> written = new ArrayList<>();
    private int consumed;

    private final IdentityBridgeHandoffService service = new IdentityBridgeHandoffService(mirror, written::add, claim -> {
        consumed++;
        return ConsentConfirmTokenPort.Outcome.CONSUMED;
    }, ConsentConfirmTokenIssuePort.DENY_ALL, clock, 10L, new SecureRandom(), false);

    private static AccountStatusMirror row(Long revokedAfter, Long mcpRevokedAfter) {
        return new AccountStatusMirror(AccountStatus.ACTIVE, 1, revokedAfter, mcpRevokedAfter, "GRANTED");
    }

    private ResponseEntity<Object> confirm(LoginEvidence login, Long issuedAt) {
        try {
            var grant = service.createHandoff(account, "client-42", "uid-A", "a".repeat(64), "t".repeat(43), "1".repeat(64),
                    "read write", login, issuedAt);
            return ResponseEntity.ok(grant);
        } catch (com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException refused) {
            return new DevAiConsentConfirmController(service, "https://fe.example.test", new MockEnvironment()).refused(refused);
        }
    }

    /** 필터는 첫 번째 상태를, 서비스는 두 번째 상태를 읽는다. */
    private ResponseEntity<Object> through(AccountStatusMirror first, AccountStatusMirror second) throws Exception {
        reads.clear();
        reads.add(first);
        reads.add(second);
        String bearer = Jwts.builder().issuer("iss").audience().add("aud").and().subject(account.toString())
                .id(UUID.randomUUID().toString()).issuedAt(Date.from(Instant.ofEpochSecond(ISSUED)))
                .expiration(Date.from(Instant.ofEpochSecond(NOW + 600)))
                .claim("login_method", "password").claim("login_at", ISSUED).claim("login_interaction", "uid-A").claim("login_ref", "r")
                .signWith(Keys.hmacShaKeyFor(KEY), Jwts.SIG.HS256).compact();
        var filter = new DevAiConsentBearerFilter(new DevAiAccessTokenVerifier(() -> KEY, "iss", "aud", clock), mirror, id -> false);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", DevAiConsentConfirmController.PATH);
        request.addHeader("Authorization", "Bearer " + bearer);
        List<ResponseEntity<Object>> answered = new ArrayList<>();
        filter.doFilter(request, new MockHttpServletResponse(),
                (q, s) -> {
                    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                    answered.add(confirm(DevAiConsentBearerFilter.loginOf(authentication), DevAiConsentBearerFilter.issuedAtOf(authentication)));
                });
        assertThat(answered).as("필터는 첫 번째 상태로 통과시킨다").hasSize(1);
        return answered.getFirst();
    }

    private void refused(ResponseEntity<Object> answer) {
        assertThat(answer.getStatusCode().value()).isEqualTo(401);
        assertThat(answer.getBody()).isEqualTo(new DevAiConsentConfirmController.ErrorResponse("UNAUTHENTICATED", null));
        assertThat(consumed).as("동의 토큰은 소비하지 않는다").isZero();
        assertThat(written).as("동의 시각을 기록하지 않는다").isEmpty();
    }

    @Test
    void 서비스가_읽은_폐기_시각이_발급_시각_이상이면_거부한다() throws Exception {
        for (long marker : new long[] {ISSUED, ISSUED + 1, NOW + 10}) {
            refused(through(row(null, null), row(marker, null)));
            refused(through(row(null, null), row(null, marker)));
            refused(through(row(null, null), row(marker, marker)));
        }
    }

    @Test
    void 발급_시각이_폐기_시각보다_뒤이면_통과한다() throws Exception {
        assertThat(through(row(null, null), row(ISSUED - 1, ISSUED - 1)).getStatusCode().value()).isEqualTo(200);
        assertThat(consumed).isEqualTo(1);
        assertThat(written).hasSize(1);
    }

    @Test
    void 발급_시각이_없으면_거부한다() {
        reads.add(row(null, null));
        refused(confirm(LoginEvidence.password(ISSUED, "uid-A", "r"), null));
        assertThat(DevAiConsentBearerFilter.issuedAtOf(new TestingAuthenticationToken(account.toString(), ""))).isNull();
    }

    @Test
    void 연결_해제용_판정은_계정_폐기_시각만_본다() {
        assertThat(row(null, ISSUED).acceptsAccessIssuedAt(ISSUED)).isTrue();
        assertThat(row(null, ISSUED).acceptsConsentAccessIssuedAt(ISSUED)).isFalse();
        assertThat(row(ISSUED, null).acceptsAccessIssuedAt(ISSUED)).isFalse();
    }
}
