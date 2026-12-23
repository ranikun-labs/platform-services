package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleExchangeException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort.OAuthState;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Dev AI "Google로 계속"(RPL-557, 최소 구현). 신규 가입과 기존 로그인을 같은 경로로 처리한다.
 *
 * <p>흐름: start가 state·PKCE·nonce(·동의 진입값)를 저장하고 Google로 보낸다. callback은 state를 1회 소비하고,
 * 결합 쿠키를 대조하고, code를 id_token으로 바꿔 claim을 검사한 뒤, 기존 계정이면 세션을 연다.
 * 신규 이용자와 재동의가 필요한 이용자는 {@link GoogleSignupService}의 확인 화면으로 보낸다. 콜백은 계정을 만들지 않는다.
 * 세션은 이메일 로그인과 같은 {@link DevAiSessionService#openSession}으로 발급한다(ACTIVE + GRANTED만).
 *
 * <p>FE에 나가는 오류 코드는 5종뿐이다: {@code invalid_state}, {@code google_denied}, {@code email_in_use},
 * {@code not_granted}, {@code general_error}. 세부 사유는 로그에만 남기고 사용자에게는 general_error로 준다.
 * 이메일 권위(gmail.com·googlemail.com 또는 hd claim)가 없으면 신규 가입·잠금 인수·email_in_use 판정을 하지 않는다.
 */
public class GoogleOidcLoginService {

    private static final Logger LOG = LoggerFactory.getLogger(GoogleOidcLoginService.class);

    public static final String AUTHORIZATION_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    public static final long STATE_TTL_SECONDS = 300;
    static final Set<String> GOOGLE_ISSUERS = Set.of("https://accounts.google.com", "accounts.google.com");
    static final Set<String> AUTHORITATIVE_DOMAINS = Set.of("gmail.com", "googlemail.com");

    /** FE 오류 코드 5종. 이 값만 사용자에게 보인다. */
    public static final String INVALID_STATE = "invalid_state";
    public static final String GOOGLE_DENIED = "google_denied";
    public static final String EMAIL_IN_USE = "email_in_use";
    public static final String NOT_GRANTED = "not_granted";
    public static final String GENERAL_ERROR = "general_error";

    /** 내부 사유(로그용). 사용자 코드는 모두 GENERAL_ERROR다. */
    static final String REASON_ID_TOKEN_INVALID = "id_token_invalid";
    static final String REASON_EMAIL_UNVERIFIED = "email_unverified";
    static final String REASON_EMAIL_NOT_AUTHORITATIVE = "email_not_authoritative";
    static final String REASON_EXCHANGE_FAILED = "exchange_failed";
    static final String REASON_STORE_UNAVAILABLE = "store_unavailable";
    static final String REASON_SIGNUP_CLOSED = "signup_closed";
    static final String REASON_ACCESS_RESTRICTED = "access_restricted";
    static final String REASON_ACCESS_CHECK_FAILED = "access_check_failed";
    static final String REASON_AUDIT_FAILED = "audit_failed";

    /** 감사 사건(계약 L.8, 부록 M.4). SIGNUP·PENDING_TAKEOVER는 가입 Transact가 쓴다. */
    static final String AUDIT_LOGIN = "DEV_AI_GOOGLE_LOGIN";
    static final String AUDIT_EMAIL_IN_USE = "DEV_AI_GOOGLE_EMAIL_IN_USE";
    static final String AUDIT_NOT_GRANTED = "DEV_AI_GOOGLE_NOT_GRANTED";

    /** FE 동의 진입값. 없으면 null(웹 로그인 진입). 있으면 형식 검증을 끝낸 값이다. */
    public record ConsentEntry(String clientId, String interactionUid, String bindingHash, String scope) {
    }

    /** bindingCookie 원문은 Set-Cookie에만 쓴다. toString에는 싣지 않는다. */
    public record Started(String authorizationUrl, String bindingCookie) {
        @Override
        public String toString() {
            return "Started[redacted]";
        }
    }

    public sealed interface Callback permits Succeeded, Failed, ConfirmRequired {
    }

    /** 계정도 세션도 만들지 않았다. 확인 화면에서 연령 확인과 약관 동의를 받아야 한다(부록 O.2). 원문 쿠키는 Set-Cookie에만 쓴다. */
    public record ConfirmRequired(boolean newAccount, String pendingCookie) implements Callback {
        @Override
        public String toString() {
            return "ConfirmRequired[newAccount=" + newAccount + "]";
        }
    }

    /** 원문 refresh는 응답 쿠키에만 쓴다. */
    public record Succeeded(String refreshToken, long refreshMaxAgeSeconds, ConsentEntry entry) implements Callback {
        @Override
        public String toString() {
            return "Succeeded[redacted]";
        }
    }

    /** entry는 state를 소비해 알았을 때만 있다. 모르면 null이다. errorCode는 FE 5종 중 하나다. */
    public record Failed(String errorCode, ConsentEntry entry) implements Callback {
    }

    private final OAuthStatePort states;
    private final GoogleTokenExchangePort google;
    private final GoogleAccessPolicy access;
    private final GoogleAccountPort accounts;
    private final DevAiSessionService session;
    private final GoogleSignupService signup;
    private final Clock clock;
    private final String googleClientId;
    private final String redirectUri;
    private final long clockSkewSeconds;

    public GoogleOidcLoginService(OAuthStatePort states, GoogleTokenExchangePort google, GoogleAccessPolicy access, GoogleAccountPort accounts,
                                  DevAiSessionService session, GoogleSignupService signup, Clock clock, String googleClientId, String redirectUri,
                                  long clockSkewSeconds) {
        this.states = Objects.requireNonNull(states);
        this.google = Objects.requireNonNull(google);
        this.access = Objects.requireNonNull(access);
        this.accounts = Objects.requireNonNull(accounts);
        this.session = Objects.requireNonNull(session);
        this.signup = Objects.requireNonNull(signup);
        this.clock = Objects.requireNonNull(clock);
        this.googleClientId = Objects.requireNonNull(googleClientId);
        this.redirectUri = Objects.requireNonNull(redirectUri);
        this.clockSkewSeconds = clockSkewSeconds;
    }

    /** entry가 null이면 웹 로그인 진입이다(prompt=select_account만). entry가 있으면 max_age=0을 더한다. auth_time은 요청하지 않는다. */
    public Started start(ConsentEntry entry) {
        long now = clock.instant().getEpochSecond();
        String state = SecureTokenGenerator.urlToken();
        String verifier = SecureTokenGenerator.urlToken();
        String nonce = SecureTokenGenerator.urlToken();
        String bindingCookie = SecureTokenGenerator.urlToken();
        states.save(sha256Hex(state), new OAuthState(verifier, nonce,
                entry == null ? null : entry.clientId(), entry == null ? null : entry.interactionUid(),
                entry == null ? null : entry.bindingHash(), entry == null ? null : entry.scope(),
                sha256Hex(bindingCookie), now + STATE_TTL_SECONDS));
        String challenge = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        List<String> params = new ArrayList<>(List.of(
                "client_id", googleClientId,
                "redirect_uri", redirectUri,
                "response_type", "code",
                "scope", "openid email profile",
                "state", state,
                "nonce", nonce,
                "code_challenge", challenge,
                "code_challenge_method", "S256",
                "prompt", "select_account"));
        if (entry != null) {
            // 부탁일 뿐이고 보냈다는 사실은 재인증 증거가 아니다. 연결 동의는 연결 확인으로 판정한다(부록 M.7).
            params.add("max_age");
            params.add("0");
        }
        return new Started(AUTHORIZATION_ENDPOINT + "?" + query(params), bindingCookie);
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
            return general(REASON_STORE_UNAVAILABLE, null);
        }
        if (record == null) {
            return new Failed(INVALID_STATE, null);
        }
        ConsentEntry entry = record.consentClientId() == null ? null
                : new ConsentEntry(record.consentClientId(), record.interactionUid(), record.bindingHash(), record.scope());
        if (bindingCookie == null || bindingCookie.isBlank()
                || !MessageDigest.isEqual(sha256Hex(bindingCookie).getBytes(StandardCharsets.US_ASCII),
                record.bindingCookieHash().getBytes(StandardCharsets.US_ASCII))) {
            return new Failed(INVALID_STATE, entry);
        }
        if (error != null) {
            return new Failed(GOOGLE_DENIED, entry);
        }
        if (code == null || code.isBlank()) {
            return general(REASON_EXCHANGE_FAILED, entry);
        }
        GoogleIdToken token;
        try {
            token = google.exchange(code, record.codeVerifier(), redirectUri);
        } catch (GoogleExchangeException failure) {
            return general(REASON_EXCHANGE_FAILED, entry);
        }
        // 교환에 걸린 시간만큼 iat가 앞서 보이지 않게 시계를 다시 읽는다.
        now = clock.instant().getEpochSecond();
        long startedAt = record.expiresAt() - STATE_TTL_SECONDS;
        Optional<String> claimFailure = checkClaims(token, googleClientId, record.nonce(), startedAt, now, clockSkewSeconds);
        if (claimFailure.isPresent()) {
            if (REASON_EMAIL_UNVERIFIED.equals(claimFailure.get())) {
                return general(REASON_EMAIL_UNVERIFIED, entry);
            }
            return general(REASON_ID_TOKEN_INVALID, entry);
        }
        Optional<String> email = DevAiEmail.normalize(token.email());
        if (email.isEmpty()) {
            return general(REASON_ID_TOKEN_INVALID, entry);
        }
        // 용도(로그인·가입·연결·해제)와 기존 연결 여부를 가리지 않고, 계정을 읽거나 쓰기 전에 판정한다.
        try {
            if (!access.allows(email.get())) {
                return general(REASON_ACCESS_RESTRICTED, entry);
            }
        } catch (RuntimeException keyUnavailable) {
            return general(REASON_ACCESS_CHECK_FAILED, entry);
        }
        LoginEvidence login = LoginEvidence.google(now, entry == null ? null : entry.interactionUid(), SecureTokenGenerator.urlToken());
        GoogleAccountPort.Resolution resolution;
        try {
            resolution = accounts.resolve(token.sub(), email.get(), emailAuthoritative(email.get(), token.hd()));
        } catch (AccountStatusStoreException unavailable) {
            return general(REASON_STORE_UNAVAILABLE, entry);
        }
        return switch (resolution) {
            case GoogleAccountPort.EmailInUse inUse -> {
                auditRefusal(inUse.accountId(), AUDIT_EMAIL_IN_USE, entry, now);
                yield new Failed(EMAIL_IN_USE, entry);
            }
            case GoogleAccountPort.NotAuthoritative ignored -> general(REASON_EMAIL_NOT_AUTHORITATIVE, entry);
            // 가입 스위치가 꺼졌다. 리디렉트 흐름이라 HTTP 503 대신 일반 실패 코드로 돌리고, 사유는 로그에만 남긴다.
            case GoogleAccountPort.SignupClosed ignored -> general(REASON_SIGNUP_CLOSED, entry);
            case GoogleAccountPort.Linked linked -> existing(linked.accountId(), login, entry, now);
            case GoogleAccountPort.SignupEligible ignored -> confirmation(true, () -> signup.openSignup(token.sub(), email.get(), entry), entry);
        };
    }

    /** 동의가 유효하면 바로 로그인한다. 다시 동의해야 하면 이용할 수 있는 계정인지 먼저 확인하고 재동의 대기를 만든다. */
    private Callback existing(UUID accountId, LoginEvidence login, ConsentEntry entry, long now) {
        try {
            if (!signup.needsAgreement(accountId)) {
                return open(accountId, login, entry, now);
            }
            if (!signup.usable(accountId, clock.instant().getEpochSecond())) {
                auditRefusal(accountId, AUDIT_NOT_GRANTED, entry, now);
                return new Failed(NOT_GRANTED, entry);
            }
        } catch (AccountStatusStoreException unavailable) {
            return general(REASON_STORE_UNAVAILABLE, entry);
        }
        return confirmation(false, () -> signup.openReagreement(accountId, entry), entry);
    }

    private static Callback confirmation(boolean newAccount, java.util.function.Supplier<String> pending, ConsentEntry entry) {
        try {
            return new ConfirmRequired(newAccount, pending.get());
        } catch (AccountStatusStoreException unavailable) {
            return general(REASON_STORE_UNAVAILABLE, entry);
        }
    }

    /** 로그인 감사와 연결 요청은 세션과 같은 트랜잭션에 기록한다. 연결 요청은 소비한 state에 저장돼 있던 값이다(콜백 쿼리가 아니다). */
    private Callback open(UUID accountId, LoginEvidence login, ConsentEntry entry, long now) {
        SessionOpening opening = new SessionOpening(login, new SessionOpening.Audit(AUDIT_LOGIN, entryKind(entry), null));
        return switch (session.openSession(accountId, opening)) {
            case DevAiSessionService.LoginSuccess ok -> new Succeeded(ok.refreshToken(), ok.refreshMaxAgeSeconds(), entry);
            case DevAiSessionService.LoginNotGranted ignored -> {
                auditRefusal(accountId, AUDIT_NOT_GRANTED, entry, now);
                yield new Failed(NOT_GRANTED, entry);
            }
            case DevAiSessionService.LoginInvalidInput ignored -> general("session_invalid_input", entry);
            case DevAiSessionService.LoginUnauthenticated ignored -> general("session_unauthenticated", entry);
            case DevAiSessionService.LoginUnavailable ignored -> general(REASON_STORE_UNAVAILABLE, entry);
        };
    }

    /** 거부는 감사 결과와 무관하게 그대로다. 못 남겼으면 식별자 없는 고정 코드만 로그에 남긴다. */
    private void auditRefusal(UUID accountId, String action, ConsentEntry entry, long now) {
        try {
            accounts.recordRefusal(accountId, action, entryKind(entry), now);
        } catch (RuntimeException notRecorded) {
            LOG.warn("google login audit failed: reason={} action={}", REASON_AUDIT_FAILED, action);
        }
    }

    static String entryKind(ConsentEntry entry) {
        return entry == null ? "web" : "connect";
    }

    /** 사용자에게는 general_error만 보이고, 내부 사유는 로그에만 남는다(이메일·토큰 값은 싣지 않는다). */
    private static Failed general(String reason, ConsentEntry entry) {
        LOG.info("google login refused: reason={}", reason);
        return new Failed(GENERAL_ERROR, entry);
    }

    /** gmail.com·googlemail.com이거나 Google Workspace hd claim이 있을 때만 이메일 권위가 있다. */
    static boolean emailAuthoritative(String normalizedEmail, String hd) {
        if (hd != null && !hd.isBlank()) {
            return true;
        }
        int at = normalizedEmail.lastIndexOf('@');
        return at >= 0 && AUTHORITATIVE_DOMAINS.contains(normalizedEmail.substring(at + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * id_token claim 검사. 서명은 검사하지 않는다(token endpoint TLS 직접 응답). 실패 사유를 돌려준다.
     * email_verified가 true가 아니면 REASON_EMAIL_UNVERIFIED, 나머지 형식·대상 불일치는 REASON_ID_TOKEN_INVALID다.
     */
    static Optional<String> checkClaims(GoogleIdToken token, String clientId, String nonce, long startedAt, long now, long skewSeconds) {
        if (token == null || token.iss() == null || !GOOGLE_ISSUERS.contains(token.iss())) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        if (!clientId.equals(token.aud()) || (token.azp() != null && !clientId.equals(token.azp()))) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        if (token.exp() == null || token.exp() <= now - skewSeconds) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        // 이번 시도에서 새로 발급된 응답이어야 한다(부록 M.2 E6).
        if (token.iat() == null || token.iat() > now + skewSeconds || token.iat() < startedAt - skewSeconds) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        if (token.nonce() == null || nonce == null || !MessageDigest.isEqual(
                token.nonce().getBytes(StandardCharsets.UTF_8), nonce.getBytes(StandardCharsets.UTF_8))) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        if (token.sub() == null || token.sub().isBlank() || token.email() == null || token.email().isBlank()) {
            return Optional.of(REASON_ID_TOKEN_INVALID);
        }
        if (!Boolean.TRUE.equals(token.emailVerified())) {
            return Optional.of(REASON_EMAIL_UNVERIFIED);
        }
        return Optional.empty();
    }

    private static String query(List<String> pairs) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i + 1 < pairs.size(); i += 2) {
            if (i > 0) {
                out.append('&');
            }
            out.append(URLEncoder.encode(pairs.get(i), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(pairs.get(i + 1), StandardCharsets.UTF_8));
        }
        return out.toString();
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
