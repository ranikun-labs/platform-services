package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleExchangeException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort.OAuthState;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Dev AI "Google로 계속"(RPL-557, 최소 구현). 신규 가입과 기존 로그인을 같은 경로로 처리한다.
 *
 * <p>흐름: start가 state·PKCE·nonce·동의 진입값을 저장하고 Google로 보낸다. callback은 state를 1회 소비하고,
 * 브라우저 결합 쿠키를 대조하고, code를 id_token으로 바꿔 claim을 검사한 뒤, 계정을 확정하고 세션을 연다.
 * 세션 발급은 이메일 로그인과 같은 {@link DevAiSessionService#openSession}을 쓴다. 그래서 ACTIVE + GRANTED가 아니면 세션이 나가지 않는다.
 *
 * <p>검증된 Google 이메일은 SES 인증 코드를 생략한다. 같은 이메일의 인증 완료 계정은 자동 연결하지 않고 {@code email_in_use}로 막는다.
 * 실패 코드는 FE가 보는 값이라 바꾸지 않는다(기존 {@code DEV_AI_NOT_GRANTED}, {@code temporarily_unavailable}을 재사용).
 */
public class GoogleOidcLoginService {

    public static final String AUTHORIZATION_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    public static final long STATE_TTL_SECONDS = 300;
    static final List<String> GOOGLE_ISSUERS = List.of("https://accounts.google.com", "accounts.google.com");

    public static final String INVALID_STATE = "invalid_state";
    public static final String GOOGLE_DENIED = "google_denied";
    public static final String EXCHANGE_FAILED = "google_exchange_failed";
    public static final String ID_TOKEN_INVALID = "id_token_invalid";
    public static final String EMAIL_UNVERIFIED = "google_email_unverified";
    public static final String EMAIL_IN_USE = "email_in_use";
    public static final String NOT_GRANTED = "DEV_AI_NOT_GRANTED";
    public static final String UNAVAILABLE = "temporarily_unavailable";

    /** FE 동의 진입값. 형식 검증은 어댑터(컨트롤러)가 기존 규칙으로 끝낸 뒤 넘긴다. */
    public record ConsentEntry(String clientId, String interactionUid, String bindingHash, String scope) {
    }

    /** bindingCookie 원문은 Set-Cookie에만 쓴다. toString에는 싣지 않는다. */
    public record Started(String authorizationUrl, String bindingCookie) {
        @Override
        public String toString() {
            return "Started[redacted]";
        }
    }

    public sealed interface Callback permits Succeeded, Failed {
    }

    /** 원문 refresh는 응답 쿠키에만 쓴다. */
    public record Succeeded(String refreshToken, long refreshMaxAgeSeconds, ConsentEntry entry) implements Callback {
        @Override
        public String toString() {
            return "Succeeded[redacted]";
        }
    }

    /** entry는 state를 소비해 알았을 때만 있다. 모르면 null이다. */
    public record Failed(String errorCode, ConsentEntry entry) implements Callback {
    }

    private final OAuthStatePort states;
    private final GoogleTokenExchangePort google;
    private final GoogleAccountPort accounts;
    private final DevAiSessionService session;
    private final Clock clock;
    private final String googleClientId;
    private final String redirectUri;
    private final long clockSkewSeconds;

    public GoogleOidcLoginService(OAuthStatePort states, GoogleTokenExchangePort google, GoogleAccountPort accounts,
                                  DevAiSessionService session, Clock clock, String googleClientId, String redirectUri,
                                  long clockSkewSeconds) {
        this.states = Objects.requireNonNull(states);
        this.google = Objects.requireNonNull(google);
        this.accounts = Objects.requireNonNull(accounts);
        this.session = Objects.requireNonNull(session);
        this.clock = Objects.requireNonNull(clock);
        this.googleClientId = Objects.requireNonNull(googleClientId);
        this.redirectUri = Objects.requireNonNull(redirectUri);
        this.clockSkewSeconds = clockSkewSeconds;
    }

    public Started start(ConsentEntry entry) {
        Objects.requireNonNull(entry);
        long now = clock.instant().getEpochSecond();
        String state = SecureTokenGenerator.urlToken();
        String verifier = SecureTokenGenerator.urlToken();
        String nonce = SecureTokenGenerator.urlToken();
        String bindingCookie = SecureTokenGenerator.urlToken();
        states.save(sha256Hex(state), new OAuthState(verifier, nonce, entry.clientId(), entry.interactionUid(),
                entry.bindingHash(), entry.scope(), sha256Hex(bindingCookie), now + STATE_TTL_SECONDS));
        String challenge = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        String query = query(List.of(
                "client_id", googleClientId,
                "redirect_uri", redirectUri,
                "response_type", "code",
                "scope", "openid email profile",
                "state", state,
                "nonce", nonce,
                "code_challenge", challenge,
                "code_challenge_method", "S256"));
        return new Started(AUTHORIZATION_ENDPOINT + "?" + query, bindingCookie);
    }

    public Callback complete(String code, String state, String error, String bindingCookie) {
        long now = clock.instant().getEpochSecond();
        if (state == null || state.isBlank()) {
            return new Failed(INVALID_STATE, null);
        }
        OAuthState record;
        try {
            record = states.consume(sha256Hex(state), now).orElse(null);
        } catch (AccountStatusStoreException unavailable) {
            return new Failed(UNAVAILABLE, null);
        }
        if (record == null) {
            return new Failed(INVALID_STATE, null);
        }
        ConsentEntry entry = new ConsentEntry(record.consentClientId(), record.interactionUid(), record.bindingHash(), record.scope());
        if (bindingCookie == null || bindingCookie.isBlank()
                || !MessageDigest.isEqual(sha256Hex(bindingCookie).getBytes(StandardCharsets.US_ASCII),
                record.bindingCookieHash().getBytes(StandardCharsets.US_ASCII))) {
            return new Failed(INVALID_STATE, entry);
        }
        if (error != null) {
            return new Failed(GOOGLE_DENIED, entry);
        }
        if (code == null || code.isBlank()) {
            return new Failed(EXCHANGE_FAILED, entry);
        }
        GoogleIdToken token;
        try {
            token = google.exchange(code, record.codeVerifier(), redirectUri);
        } catch (GoogleExchangeException failure) {
            return new Failed(EXCHANGE_FAILED, entry);
        }
        Optional<String> claimFailure = checkClaims(token, googleClientId, record.nonce(), now, clockSkewSeconds);
        if (claimFailure.isPresent()) {
            return new Failed(claimFailure.get(), entry);
        }
        Optional<String> email = DevAiEmail.normalize(token.email());
        if (email.isEmpty()) {
            return new Failed(ID_TOKEN_INVALID, entry);
        }
        GoogleAccountPort.Resolution resolution;
        try {
            resolution = accounts.resolve(token.sub(), email.get(), SecureTokenGenerator.uuidV4(), now);
        } catch (AccountStatusStoreException unavailable) {
            return new Failed(UNAVAILABLE, entry);
        }
        return switch (resolution) {
            case GoogleAccountPort.EmailInUse ignored -> new Failed(EMAIL_IN_USE, entry);
            case GoogleAccountPort.Linked linked -> open(linked.accountId(), entry);
            case GoogleAccountPort.Created created -> open(created.accountId(), entry);
        };
    }

    private Callback open(UUID accountId, ConsentEntry entry) {
        return switch (session.openSession(accountId)) {
            case DevAiSessionService.LoginSuccess ok -> new Succeeded(ok.refreshToken(), ok.refreshMaxAgeSeconds(), entry);
            case DevAiSessionService.LoginNotGranted ignored -> new Failed(NOT_GRANTED, entry);
            case DevAiSessionService.LoginInvalidInput ignored -> new Failed(UNAVAILABLE, entry);
            case DevAiSessionService.LoginUnauthenticated ignored -> new Failed(UNAVAILABLE, entry);
            case DevAiSessionService.LoginUnavailable ignored -> new Failed(UNAVAILABLE, entry);
        };
    }

    /**
     * id_token claim 검사. 서명은 검사하지 않는다(token endpoint TLS 직접 응답). 실패 코드를 돌려준다.
     * email_verified가 true가 아니면 EMAIL_UNVERIFIED, 나머지 형식·대상 불일치는 ID_TOKEN_INVALID다.
     */
    static Optional<String> checkClaims(GoogleIdToken token, String clientId, String nonce, long now, long skewSeconds) {
        if (token == null || token.iss() == null || !GOOGLE_ISSUERS.contains(token.iss())) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (!clientId.equals(token.aud()) || (token.azp() != null && !clientId.equals(token.azp()))) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (token.exp() == null || token.exp() <= now - skewSeconds) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (token.iat() == null || token.iat() > now + skewSeconds) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (token.nonce() == null || nonce == null || !MessageDigest.isEqual(
                token.nonce().getBytes(StandardCharsets.UTF_8), nonce.getBytes(StandardCharsets.UTF_8))) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (token.sub() == null || token.sub().isBlank() || token.email() == null || token.email().isBlank()) {
            return Optional.of(ID_TOKEN_INVALID);
        }
        if (!Boolean.TRUE.equals(token.emailVerified())) {
            return Optional.of(EMAIL_UNVERIFIED);
        }
        return Optional.empty();
    }

    private static String query(List<String> pairs) {
        return java.util.stream.IntStream.range(0, pairs.size() / 2)
                .mapToObj(i -> URLEncoder.encode(pairs.get(2 * i), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(pairs.get(2 * i + 1), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }
}
