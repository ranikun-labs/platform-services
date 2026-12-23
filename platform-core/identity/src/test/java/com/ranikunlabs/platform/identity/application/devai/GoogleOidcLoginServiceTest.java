package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Failed;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Started;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    /** 동의가 유효한 이용자(needsAgreement=false)를 기본으로 한다. */
    private final GoogleSignupService signup = mock(GoogleSignupService.class);

    private GoogleOidcLoginService service() {
        return service(GoogleAccessPolicy.open());
    }

    private GoogleOidcLoginService service(GoogleAccessPolicy access) {
        return new GoogleOidcLoginService(states, google, access, accounts, session, signup, clock, CLIENT, REDIRECT, 10);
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
    void aLinkedAccountGetsSessionAndStateIsSingleUse() {
        UUID account = UUID.randomUUID();
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(eq("code-1"), any(), eq(REDIRECT))).thenReturn(validToken(nonce, true));
        when(accounts.resolve(eq("sub-1"), eq("user@gmail.com"), anyBoolean()))
                .thenReturn(new GoogleAccountPort.Linked(account));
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
        verify(accounts, never()).resolve(any(), any(), anyBoolean());
    }

    @Test
    void nonAuthoritativeEmailDoesNotCreateOrReportInUse() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true, "user@corp.example", null, NOW - 5));
        when(accounts.resolve(any(), any(), eq(false))).thenReturn(new GoogleAccountPort.NotAuthoritative());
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
        when(accounts.resolve(any(), any(), eq(true))).thenReturn(new GoogleAccountPort.Linked(account));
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
        when(accounts.resolve(any(), any(), anyBoolean())).thenReturn(new GoogleAccountPort.EmailInUse(UUID.randomUUID()));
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
        when(accounts.resolve(any(), any(), anyBoolean())).thenThrow(new AccountStatusStoreException("down", null));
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
        when(accounts.resolve(any(), any(), anyBoolean())).thenReturn(new GoogleAccountPort.Linked(account));
        when(session.openSession(eq(account), any())).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("x", Instant.ofEpochSecond(NOW + 900)), "refresh-raw", 3600));
        return service().complete("code-1", param(started.authorizationUrl(), "state"), null, started.bindingCookie());
    }

    @Test
    void theStartNeverAsksForAuthTime() {
        assertThat(service().start(ENTRY).authorizationUrl()).doesNotContain("claims", "auth_time");
        assertThat(service().start(null).authorizationUrl()).doesNotContain("claims", "auth_time");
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

    /** auth_time이 오더라도 기록하지 않는다. 로그인 방법, 연결 요청, 콜백 시각만 남긴다(부록 M.2·M.7.2). */
    @Test
    void theSessionRecordsTheMethodTheStoredConnectionRequestAndTheCallbackTimeOnly() {
        for (ConsentEntry entry : new ConsentEntry[] {ENTRY, null}) {
            for (Long authTime : new Long[] {null, NOW, NOW - 600, NOW - 601, NOW + 11}) {
                org.mockito.Mockito.clearInvocations(session);
                assertThat(callback(entry, NOW, authTime)).isInstanceOf(Succeeded.class);
                var opening = org.mockito.ArgumentCaptor.forClass(SessionOpening.class);
                verify(session).openSession(any(), opening.capture());
                var login = opening.getValue().login();
                assertThat(login.ref()).hasSizeGreaterThanOrEqualTo(43);
                assertThat(login).isEqualTo(LoginEvidence.google(NOW, entry == null ? null : "uid-1", login.ref()));
                assertThat(login.authenticatedAt()).isNull();
                assertThat(opening.getValue().audit())
                        .isEqualTo(new SessionOpening.Audit("DEV_AI_GOOGLE_LOGIN", entry == null ? "web" : "connect", null));
            }
        }
    }

    @Test
    void aFailedRefusalAuditKeepsTheSameRefusal() {
        org.mockito.Mockito.doThrow(new AccountStatusStoreException("down", null))
                .when(accounts).recordRefusal(any(), any(), any(), anyLong());
        Started started = start();
        when(google.exchange(any(), any(), any())).thenReturn(validToken(param(started.authorizationUrl(), "nonce"), true));
        when(accounts.resolve(any(), any(), anyBoolean()))
                .thenReturn(new GoogleAccountPort.EmailInUse(UUID.randomUUID()));
        assertThat(service().complete("c", param(started.authorizationUrl(), "state"), null, started.bindingCookie()))
                .isEqualTo(new Failed(GoogleOidcLoginService.EMAIL_IN_USE, ENTRY));
        verify(accounts).recordRefusal(any(), eq("DEV_AI_GOOGLE_EMAIL_IN_USE"), eq("connect"), anyLong());
    }

    // ---- 이용 범위 -------------------------------------------------------------------

    private static final String LISTED = "k1#" + "a".repeat(64);
    private static final String UNLISTED = "k1#" + "b".repeat(64);

    private void assertRefusedBeforeAccountWork(EmailIndexKeyer keyer) {
        Started started = start();
        when(google.exchange(any(), any(), any())).thenReturn(validToken(param(started.authorizationUrl(), "nonce"), true));
        assertThat(service(GoogleAccessPolicy.parse("restricted", LISTED, "k1", keyer))
                .complete("c", param(started.authorizationUrl(), "state"), null, started.bindingCookie()))
                .isEqualTo(new Failed(GoogleOidcLoginService.GENERAL_ERROR, ENTRY));
        verifyNoInteractions(accounts, session, signup);
    }

    @Test
    void anUnlistedEmailIsRefusedBeforeAnyAccountIsReadOrWritten() {
        assertRefusedBeforeAccountWork(email -> UNLISTED);
    }

    @Test
    void anEmailThatCannotBeCheckedIsRefused() {
        assertRefusedBeforeAccountWork(email -> {
            throw new IllegalStateException("secret could not be loaded");
        });
    }

    @Test
    void theAccessSettingHasNoDefaultAndErrorsDoNotShowTheValue() {
        for (String mode : new String[] {null, "", " ", "OPEN", "restricted ", "allowlist"}) {
            assertThatThrownBy(() -> GoogleAccessPolicy.parse(mode, LISTED, "k1", email -> LISTED)).isInstanceOf(IllegalStateException.class);
        }
        for (String list : new String[] {null, "", " ", ",", LISTED + ",", LISTED + ", " + UNLISTED, LISTED.toUpperCase(), LISTED + "a",
                LISTED.replace("k1#", "k2#"), LISTED.substring(3), "user@gmail.com", LISTED + ",user@gmail.com"}) {
            assertThatThrownBy(() -> GoogleAccessPolicy.parse("restricted", list, "k1", email -> LISTED))
                    .isInstanceOf(IllegalStateException.class).message().doesNotContain("user@", "aaaa");
        }
        assertThatThrownBy(() -> GoogleAccessPolicy.parse("open", LISTED, "k1", email -> LISTED)).isInstanceOf(IllegalStateException.class);
        assertThat(GoogleAccessPolicy.parse("open", "", "k1", email -> UNLISTED).allows("user@gmail.com")).isTrue();
        assertThat(GoogleAccessPolicy.parse("restricted", LISTED + "," + LISTED, "k1", email -> LISTED).allows("user@gmail.com")).isTrue();
    }
}
