package com.ranikunlabs.platform.identity.application.devai;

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
                return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("missing " + name);
    }

    private GoogleIdToken validToken(String nonce, boolean verified) {
        return new GoogleIdToken("https://accounts.google.com", "sub-1", CLIENT, CLIENT, nonce,
                "User@Example.test", verified, NOW + 600, NOW - 5);
    }

    private Started start() {
        return service().start(ENTRY);
    }

    @Test
    void startStoresOnlyHashesAndBuildsPkceAuthorizationUrl() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        assertThat(stateRows).doesNotContainKey(state);
        assertThat(stateRows).hasSize(1);
        assertThat(param(started.authorizationUrl(), "code_challenge_method")).isEqualTo("S256");
        assertThat(param(started.authorizationUrl(), "client_id")).isEqualTo(CLIENT);
        assertThat(param(started.authorizationUrl(), "scope")).isEqualTo("openid email profile");
    }

    @Test
    void newOrLinkedAccountGetsSessionAndStateIsSingleUse() {
        UUID account = UUID.randomUUID();
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(eq("code-1"), any(), eq(REDIRECT))).thenReturn(validToken(nonce, true));
        when(accounts.resolve(eq("sub-1"), eq("user@example.test"), any(), anyLong()))
                .thenReturn(new GoogleAccountPort.Created(account));
        when(session.openSession(account)).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("x", Instant.ofEpochSecond(NOW + 900)), "refresh-raw", 3600));

        GoogleOidcLoginService service = service();
        var callback = service.complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isInstanceOf(Succeeded.class);
        assertThat(((Succeeded) callback).entry()).isEqualTo(ENTRY);

        // 같은 state 재사용은 실패한다.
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
    void unverifiedGoogleEmailIsRejectedBeforeAccountWork() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, false));
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.EMAIL_UNVERIFIED, ENTRY));
        verify(accounts, never()).resolve(any(), any(), any(), anyLong());
    }

    @Test
    void emailInUseDoesNotOpenSession() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true));
        when(accounts.resolve(any(), any(), any(), anyLong())).thenReturn(new GoogleAccountPort.EmailInUse());
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.EMAIL_IN_USE, ENTRY));
        verify(session, never()).openSession(any());
    }

    @Test
    void newGoogleAccountWithoutGrantEndsAsNotGranted() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        UUID account = UUID.randomUUID();
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true));
        when(accounts.resolve(any(), any(), any(), anyLong())).thenReturn(new GoogleAccountPort.Created(account));
        when(session.openSession(account)).thenReturn(new DevAiSessionService.LoginNotGranted());
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.NOT_GRANTED, ENTRY));
    }

    @Test
    void storeFailureDuringResolveIsTemporarilyUnavailable() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        String nonce = param(started.authorizationUrl(), "nonce");
        when(google.exchange(any(), any(), any())).thenReturn(validToken(nonce, true));
        when(accounts.resolve(any(), any(), any(), anyLong())).thenThrow(new AccountStatusStoreException("down", null));
        var callback = service().complete("code-1", state, null, started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.UNAVAILABLE, ENTRY));
    }

    @Test
    void googleErrorParameterIsReportedAfterStateCheck() {
        Started started = start();
        String state = param(started.authorizationUrl(), "state");
        var callback = service().complete(null, state, "access_denied", started.bindingCookie());
        assertThat(callback).isEqualTo(new Failed(GoogleOidcLoginService.GOOGLE_DENIED, ENTRY));
    }

    @Test
    void claimChecksRejectWrongIssuerAudienceNonceExpiryAndFutureIat() {
        String nonce = "n";
        GoogleIdToken ok = validToken(nonce, true);
        assertThat(GoogleOidcLoginService.checkClaims(ok, CLIENT, nonce, NOW, 10)).isEmpty();
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("https://evil.test", "s", CLIENT, CLIENT, nonce,
                "e", true, NOW + 60, NOW), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", "other", CLIENT, nonce,
                "e", true, NOW + 60, NOW), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, "wrong",
                "e", true, NOW + 60, NOW), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, nonce,
                "e", true, NOW - 100, NOW), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, CLIENT, nonce,
                "e", true, NOW + 60, NOW + 500), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
        assertThat(GoogleOidcLoginService.checkClaims(new GoogleIdToken("accounts.google.com", "s", CLIENT, "other-azp", nonce,
                "e", true, NOW + 60, NOW), CLIENT, nonce, NOW, 10)).contains(GoogleOidcLoginService.ID_TOKEN_INVALID);
    }
}
