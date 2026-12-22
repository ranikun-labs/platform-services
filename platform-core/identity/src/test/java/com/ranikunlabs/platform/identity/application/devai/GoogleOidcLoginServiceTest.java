package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Failed;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Started;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GoogleOidcLoginServiceTest {

    private static final String CLIENT = "google-client";
    private static final String REDIRECT = "https://api.example.test/api/v1/auth/dev-ai/google/callback";
    private static final long NOW = 1_800_000_000L;
    private static final ConsentEntry ENTRY = new ConsentEntry("devai-web", "uid-1", "a".repeat(64), "read write");

    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final Map<String, OAuthStatePort.OAuthState> stateRows = new HashMap<>();
    private final OAuthStatePort states = new OAuthStatePort() {
        @Override
        public void save(String stateHash, OAuthStatePort.OAuthState state) {
            stateRows.put(stateHash, state);
        }

        @Override
        public Optional<OAuthStatePort.OAuthState> consume(String stateHash, long now) {
            OAuthStatePort.OAuthState row = stateRows.remove(stateHash);
            return row == null || row.expiresAt() <= now ? Optional.empty() : Optional.of(row);
        }
    };
    private final GoogleTokenExchangePort google = mock(GoogleTokenExchangePort.class);
    private final GoogleAccountPort accounts = mock(GoogleAccountPort.class);
    private final DevAiSessionService session = mock(DevAiSessionService.class);

    private GoogleOidcLoginService service() {
        return new GoogleOidcLoginService(states, google, accounts, session, clock, CLIENT, REDIRECT, 10);
    }

    private static String param(String url, String name) {
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equals(name)) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("missing " + name);
    }

    /** email은 gmail.com이라 이메일 권위가 있다. hd는 없다. */
    private GoogleIdToken validToken(String nonce, boolean verified, String email, String hd, Long authTime) {
        return new GoogleIdToken("https://accounts.google.com", "sub-1", CLIENT, CLIENT, nonce,
                email, verified, NOW + 600, NOW - 5, hd, authTime);
    }

    private GoogleIdToken validToken(String nonce, boolean verified) {
        return validToken(nonce, verified, "User@Gmail.com", null, NOW - 5);
    }

    private Started start() {
        return service().start(ENTRY);
    }

    @Test
    void startStoresOnlyHashesAndBuildsPkceAuthorizationUrlWithSelectAccountAndMaxAge() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        assertThat(stateRows).doesNotContainKey(state);
        assertThat(stateRows).hasSize(1);
        assertThat(param(started.authorizationUrl(), "code_challenge_method")).isEqualTo("S256");
        assertThat(param(started.authorizationUrl(), "client_id")).isEqualTo(CLIENT);
        assertThat(param(started.authorizationUrl(), "scope")).isEqualTo("openid email profile");
        assertThat(param(started.authorizationUrl(), "prompt")).isEqualTo("select_account");
        assertThat(param(started.authorizationUrl(), "max_age")).isEqualTo("0");
    }

    @Test
    void webLoginStartWithoutConsentEntryHasSelectAccountOnly() {
        String url = service().start(null).authorizationUrl();
        assertThat(param(url, "prompt")).isEqualTo("select_account");
        assertThat(URI.create(url).getRawQuery()).doesNotContain("max_age");
    }

    @Test
    void newOrLinkedAccountGetsSessionAndStateIsSingleUse() {
        UUID account = UUID.randomUUID();
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(eq("code-1"), any(), eq(REDIRECT))).thenReturn(validToken(nonce, true));
        when(accounts.resolve(eq("sub-1"), eq("user@gmail.com"), any(), anyLong(), anyBoolean()))
                .thenReturn(new GoogleAccountPort.Created(account));
        when(session.openSession(eq(account), any())).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("x", Instant.ofEpochSecond(NOW + 900)), "refresh-raw", 3600));

        GoogleOidcLoginService service = service();
        var callback = service.complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isInstanceOf(Succeeded.class);
        assertThat(((Succeeded) callback).entry()).isEqualTo(ENTRY);

        var replay = service.complete("code-1", state, null, started.bindingCookie());
        assertThat(replay).isEqualTo(new Failed(GoogleOidcLoginService.INVALID_STATE, null));
    }

    @Test
    void bindingCookieMismatchIsRejectedAndNoExchangeRuns() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        var callback = service().complete("code-1", state, null, "other-cookie");
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.INVALID_STATE, ENTRY));
        verify(google, never()).exchange(any(), any(), any());
    }

    @Test
    void unverifiedGoogleEmailIsGeneralErrorBeforeAccountWork() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, false));
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, ENTRY));
        verify(accounts, never()).resolve(any(), any(), any(), anyLong(), anyBoolean());
    }

    @Test
    void nonAuthoritativeEmailDoesNotCreateOrReportInUse() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true, "user@corp.example", null, NOW - 5));
        when(accounts.resolve(any(), any(), any(), anyLong(), eq(false))).thenReturn(new GoogleAccountPort.NotAuthoritative());
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, ENTRY));
        verify(session, never()).openSession(any(), any());
    }

    @Test
    void workspaceHdClaimMakesEmailAuthoritative() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        UUID account = UUID.randomUUID();
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true, "user@corp.example", "corp.example", NOW - 5));
        when(accounts.resolve(any(), any(), any(), anyLong(), eq(true))).thenReturn(new GoogleAccountPort.Created(account));
        when(session.openSession(eq(account), any())).thenReturn(new DevAiSessionService.LoginNotGranted());
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.NOT_GRANTED, ENTRY));
    }

    @Test
    void emailInUseDoesNotOpenSession() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true));
        when(accounts.resolve(any(), any(), any(), anyLong(), anyBoolean())).thenReturn(new GoogleAccountPort.EmailInUse(UUID.randomUUID()));
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.EMAIL_IN_USE, ENTRY));
        verify(session, never()).openSession(any(), any());
    }

    @Test
    void storeFailureDuringResolveIsGeneralError() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true));
        when(accounts.resolve(any(), any(), any(), anyLong(), anyBoolean())).thenThrow(new AccountStatusStoreException("down", null));
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, ENTRY));
    }

    @Test
    void googleErrorParameterIsGoogleDeniedAfterStateCheck() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        var callback = service().complete(null, state, "access_denied", started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.GOOGLE_DENIED, ENTRY));
    }

    @Test
    void feErrorCodesAreExactlyTheFiveAgreedValues() {
        assertThat(java.util.List.of(GoogleOidcLoginService.INVALID_STATE, GoogleOidcLoginService.GOOGLE_DENIED,
                GoogleOidcLoginService.EMAIL_IN_USE, GoogleOidcLoginService.NOT_GRANTED, GoogleOidcLoginService.GENERAL_ERROR))
                .containsExactly("invalid_state", "google_denied", "email_in_use", "not_granted", "general_error");
    }

    @Test
    void claimChecksRejectWrongIssuerAudienceNonceExpiryAndFutureIat() {
        String nonce = "n";
        assertThat(GoogleOidcLoginService.checkClaims(validToken(nonce, true), CLIENT, nonce, NOW, NOW, 10)).isEmpty();
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("https://evil.test", "s", CLIENT, CLIENT, nonce,
                "e@gmail.com", true, NOW + 60, NOW, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", "other", CLIENT, nonce,
                "e@gmail.com", true, NOW + 60, NOW, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, "wrong",
                "e@gmail.com", true, NOW + 60, NOW, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, nonce,
                "e@gmail.com", true, NOW - 100, NOW, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, nonce,
                "e@gmail.com", true, NOW + 60, NOW + 500, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, "other-azp", nonce,
                "e@gmail.com", true, NOW + 60, NOW, null, null), CLIENT, nonce, NOW, NOW, 10))
                .contains(GoogleOidcLoginService.REASON_ID_TOKEN_INVALID);
    }

    @Test
    void emailAuthorityNeedsGmailDomainOrHostedDomain() {
        assertThat(GoogleOidcLoginService.emailAuthoritative("a@gmail.com", null)).isTrue();
        assertThat(GoogleOidcLoginService.emailAuthoritative("a@googlemail.com", null)).isTrue();
        assertThat(GoogleOidcLoginService.emailAuthoritative("a@corp.example", null)).isFalse();
        assertThat(GoogleOidcLoginService.emailAuthoritative("a@corp.example", "corp.example")).isTrue();
    }

    private GoogleOidcLoginService.Callback callback(ConsentEntry entry, long iat, Long authTime) {
        UUID account = UUID.randomUUID();
        Started started = service().start(entry);
        when(google.exchange(any(), any(), any())).thenReturn(new GoogleIdToken("https://accounts.google.com", "sub-1", CLIENT, CLIENT,
                param(started.authorizationUrl(), "nonce"), "user@gmail.com", true, NOW + 600, iat, null, authTime));
        when(accounts.resolve(any(), any(), any(), anyLong(), anyBoolean())).thenReturn(new GoogleAccountPort.Linked(account));
        when(session.openSession(eq(account), any())).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("x", Instant.ofEpochSecond(NOW + 900)), "refresh-raw", 3600));
        return service().complete("code-1", param(started.authorizationUrl(), "state"), null, started.bindingCookie());
    }

    @Test
    void aConnectStartAsksForAuthTimeAsAnEssentialIdTokenClaim() {
        assertThat(param(service().start(ENTRY).authorizationUrl(), "claims"))
                .isEqualTo("{\"id_token\":{\"auth_time\":{\"essential\":true}}}");
        assertThat(service().start(null).authorizationUrl()).doesNotContain("claims=");
    }

    @Test
    void idTokenMustBeIssuedDuringThisAttempt() {
        assertThat(callback(null, NOW - 10, null)).isInstanceOf(Succeeded.class);
        assertThat(callback(null, NOW + 10, null)).isInstanceOf(Succeeded.class);
        org.mockito.Mockito.clearInvocations(session);
        assertThat(callback(null, NOW - 11, null)).isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, null));
        assertThat(callback(null, NOW + 11, null)).isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, null));
        verify(session, never()).openSession(any(), any());
    }

    /** 세션에 기록하는 증거는 검증된 auth_time과 저장해 둔 연결 요청뿐이다. 없거나 벗어난 시각을 서버 시각으로 채우지 않는다. */
    @Test
    void theSessionRecordsOnlyVerifiedAuthTimeAndTheStoredConnectionRequest() {
        var connect = new SessionOpening.Audit("DEV_AI_GOOGLE_LOGIN", "connect", null);
        var noEvidence = new SessionOpening.Audit("DEV_AI_GOOGLE_LOGIN", "connect", "no_recent_auth_evidence");
        for (long ok : new long[] {NOW - 600, NOW, NOW + 10}) {
            org.mockito.Mockito.clearInvocations(session);
            assertThat(callback(ENTRY, NOW, ok)).isInstanceOf(Succeeded.class);
            verify(session).openSession(any(), eq(new SessionOpening(new LoginEvidence(ok, "uid-1"), connect)));
        }
        for (Long bad : new Long[] {null, NOW - 601, NOW + 11, Long.MIN_VALUE, Long.MAX_VALUE}) {
            org.mockito.Mockito.clearInvocations(session);
            assertThat(callback(ENTRY, NOW, bad)).isInstanceOf(Succeeded.class);
            verify(session).openSession(any(), eq(new SessionOpening(new LoginEvidence(null, "uid-1"), noEvidence)));
        }
        // 연결 없이 한 로그인은 auth_time이 있어도 증거를 남기지 않는다.
        callback(null, NOW, NOW);
        verify(session).openSession(any(), eq(new SessionOpening(LoginEvidence.NONE,
                new SessionOpening.Audit("DEV_AI_GOOGLE_LOGIN", "web", null))));
    }

    @Test
    void aFailedRefusalAuditKeepsTheSameRefusal() {
        org.mockito.Mockito.doThrow(new AccountStatusStoreException("down", null))
                .when(accounts).recordRefusal(any(), any(), any(), anyLong());
        Started started = start();
        when(google.exchange(any(), any(), any())).thenReturn(validToken(param(started.authorizationUrl(), "nonce"), true));
        when(accounts.resolve(any(), any(), any(), anyLong(), anyBoolean()))
                .thenReturn(new GoogleAccountPort.EmailInUse(UUID.randomUUID()));
        assertThat(service().complete("c", param(started.authorizationUrl(), "state"), null, started.bindingCookie()))
                .isEqualTo(new Failed(GoogleOidcLoginService.EMAIL_IN_USE, ENTRY));
        verify(accounts).recordRefusal(any(), eq("DEV_AI_GOOGLE_EMAIL_IN_USE"), eq("connect"), anyLong());
    }
}
