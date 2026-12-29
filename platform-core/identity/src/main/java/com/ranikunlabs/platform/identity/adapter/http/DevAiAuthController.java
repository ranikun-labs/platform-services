package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyStoreException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dev AI 인증 HTTP 어댑터(RPL-446 Draft, 계약 부록 J.8의 작성자 확정안 경로). 전부 POST, JSON만 받는다.
 * 이 Bean은 {@code platform.identity.dev-ai-auth.enabled=true}(+ store=dynamodb)일 때만 등록된다(어노테이션이 아니라
 * {@link DevAiAuthHttpConfiguration}이 Bean으로 만든다). 경로 문자열은 Owner 확인 전 활성화 금지다.
 * Gateway 공개 경로·CORS 목록은 이 변경에서 바꾸지 않았다.
 *
 * <p>로그인·갱신·로그아웃은 승인 Origin 정확 일치를 먼저 검사한다(없거나 다르면 403 CSRF_INVALID). 응답은 no-store다.
 * 요청 본문은 정확히 기대한 필드만 허용한다(알 수 없는 필드·누락·비문자열은 400 INVALID_REQUEST). 값은 응답·로그에 되돌리지 않는다.
 */
@org.springframework.web.bind.annotation.RestController
public class DevAiAuthController {

    /** 동의 토큰 발급·확정과 같은 형식. */
    private static final java.util.regex.Pattern INTERACTION_UID = java.util.regex.Pattern.compile("^[\\x21-\\x7e]{1,128}$");

    public static final String SIGNUP = "/api/v1/auth/dev-ai/signup";
    public static final String VERIFY_REQUEST = "/api/v1/auth/dev-ai/email-verification/request";
    public static final String VERIFY_CONFIRM = "/api/v1/auth/dev-ai/email-verification/confirm";
    public static final String LOGIN = "/api/v1/auth/dev-ai/session/login";
    public static final String REFRESH = "/api/v1/auth/dev-ai/session/refresh";
    public static final String LOGOUT = "/api/v1/auth/dev-ai/session/logout";

    private final DevAiSignupService signup;
    private final DevAiEmailVerificationService verification;
    private final DevAiSessionService session;
    private final DevAiOriginPolicy origins;
    private final DevAiRefreshCookie cookie;
    private final boolean signupEnabled;
    private final boolean emailSignupEnabled;

    public DevAiAuthController(
            DevAiSignupService signup, DevAiEmailVerificationService verification, DevAiSessionService session,
            DevAiOriginPolicy origins, DevAiRefreshCookie cookie) {
        this(signup, verification, session, origins, cookie, true);
    }

    /**
     * @param signupEnabled false면 가입 요청과 가입용 이메일 코드 발송을 서비스 호출 없이 거부한다(platform.identity.dev-ai-auth.signup-enabled).
     *                      로그인·갱신·로그아웃·인증 완료에는 영향이 없다.
     */
    public DevAiAuthController(
            DevAiSignupService signup, DevAiEmailVerificationService verification, DevAiSessionService session,
            DevAiOriginPolicy origins, DevAiRefreshCookie cookie, boolean signupEnabled) {
        this(signup, verification, session, origins, cookie, signupEnabled, false);
    }

    /**
     * @param emailSignupEnabled true면 {@code loginId}가 없는 가입과, 이메일과 가입 표식을 함께 내는 인증 요청·확인도 받는다(RPL-673).
     *                           false면 두 모양 모두 기존처럼 400이다.
     */
    public DevAiAuthController(
            DevAiSignupService signup, DevAiEmailVerificationService verification, DevAiSessionService session,
            DevAiOriginPolicy origins, DevAiRefreshCookie cookie, boolean signupEnabled, boolean emailSignupEnabled) {
        this.emailSignupEnabled = emailSignupEnabled;
        this.signup = Objects.requireNonNull(signup);
        this.verification = Objects.requireNonNull(verification);
        this.session = Objects.requireNonNull(session);
        this.origins = Objects.requireNonNull(origins);
        this.cookie = Objects.requireNonNull(cookie);
        this.signupEnabled = signupEnabled;
    }

    @PostMapping(value = SIGNUP, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> signup(@RequestBody Map<String, Object> body) {
        if (!signupEnabled) {
            return signupClosed();
        }
        if (body == null) {
            throw new InvalidBodyException();
        }
        // 확인 필드는 불리언이 섞여 있어 따로 읽는다. 나머지 필드 규칙(정해진 필드만, 모두 문자열)은 그대로다.
        DevAiAgreementBody agreement = DevAiAgreementBody.from(body);
        java.util.HashMap<String, Object> rest = new java.util.HashMap<>(body);
        rest.keySet().removeAll(DevAiAgreementBody.FIELDS);
        var agreed = new DevAiSignupService.Agreement(agreement.ageConfirmed(), agreement.termsAgreed(), agreement.termsVersion(),
                agreement.privacyNoticeVersion());
        DevAiSignupService.Result result;
        if (emailSignupEnabled && !rest.containsKey("loginId")) {
            Map<String, String> in = strict(rest, Set.of("email", "password"));
            result = signup.signupWithEmail(in.get("email"), in.get("password"), agreed);
        } else {
            Map<String, String> in = strict(rest, Set.of("loginId", "email", "password"));
            result = signup.signup(in.get("loginId"), in.get("email"), in.get("password"), agreed);
        }
        return switch (result) {
            case DevAiSignupService.ConsentRequired ignored -> error(HttpStatus.BAD_REQUEST, "SIGNUP_CONSENT_REQUIRED");
            case DevAiSignupService.TermsChanged ignored -> error(HttpStatus.CONFLICT, "TERMS_CHANGED");
            case DevAiSignupService.Unavailable ignored -> signupClosed();
            case DevAiSignupService.Created ignored -> response(HttpStatus.CREATED, Map.of("status", "verification_required"));
            // 표식 원문이 나가는 곳은 이 응답 한 곳뿐이다. 새 가입과 중복 가입의 모양이 같다.
            case DevAiSignupService.EmailSignupAccepted accepted -> response(HttpStatus.CREATED,
                    Map.of("status", "verification_required", "signupMarker", accepted.signupMarker()));
            case DevAiSignupService.InvalidInput ignored -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            // 이메일·로그인 ID가 이미 있어도 새 가입과 같은 응답이다(계정 존재를 드러내지 않는다). 겹침은 이메일 안내로만 전달한다.
            case DevAiSignupService.Conflict ignored -> response(HttpStatus.CREATED, Map.of("status", "verification_required"));
        };
    }

    @PostMapping(value = VERIFY_REQUEST, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> requestVerification(@RequestBody Map<String, Object> body) {
        if (!signupEnabled) {
            // 가입용 코드 발송도 가입 스위치에 묶는다. 계정 유무와 무관하게 같은 응답이다.
            return signupClosed();
        }
        DevAiEmailVerificationService.RequestResult result;
        if (usesSignupMarker(body)) {
            Map<String, String> in = strict(body, Set.of("email", "signupMarker"));
            result = verification.requestForSignup(in.get("email"), in.get("signupMarker"));
        } else {
            result = verification.request(strict(body, Set.of("loginId")).get("loginId"));
        }
        return switch (result) {
            // 계정이 없거나 이미 인증됐거나 쿨다운 중이어도 같은 응답이다.
            case ACCEPTED -> response(HttpStatus.ACCEPTED, Map.of("status", "accepted"));
            case INVALID_INPUT -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        };
    }

    /**
     * 가입 스위치가 꺼졌을 때의 응답. 기존 오류 코드를 재사용한다(temporarily_unavailable). 계정이 있는지 없는지, 가입이 막힌 이유를 드러내지 않는다.
     *
     * <p>가입 전 미인증 사용자의 코드 재발송도 함께 막힌다. 의도된 동작이다. 스위치는 새 유입을 닫는 장치이고, 이미 발송된 코드는
     * 수명(코드 TTL) 안에서 확인 요청으로 끝낼 수 있다. 재발송을 살리면 닫힌 동안에도 메일 발송이 계속된다.
     */
    private static ResponseEntity<Object> signupClosed() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
    }

    @PostMapping(value = VERIFY_CONFIRM, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> confirmVerification(@RequestBody Map<String, Object> body) {
        DevAiEmailVerificationService.ConfirmOutcome outcome;
        if (usesSignupMarker(body)) {
            Map<String, String> in = strict(body, Set.of("email", "signupMarker", "code"));
            outcome = verification.confirmForSignup(in.get("email"), in.get("signupMarker"), in.get("code"));
        } else {
            Map<String, String> in = strict(body, Set.of("loginId", "code"));
            outcome = verification.confirm(in.get("loginId"), in.get("code"));
        }
        // 인증 실패 코드 이름은 UNKNOWN이라 INVALID_REQUEST를 재사용한다. 만료·횟수 초과·불일치를 구분하지 않는다.
        return switch (outcome) {
            case CONFIRMED -> response(HttpStatus.OK, Map.of("status", "verified"));
            case REJECTED, INVALID_INPUT -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        };
    }

    /** 아이디 없는 가입의 인증 요청인지. 스위치가 꺼져 있으면 항상 기존 모양만 받는다. */
    private boolean usesSignupMarker(Map<String, Object> body) {
        return emailSignupEnabled && body != null && !body.containsKey("loginId");
    }

    @PostMapping(value = LOGIN, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> login(
            @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestBody Map<String, Object> body) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        // interactionUid는 선택 필드다. 연결 요청에서 온 로그인만 보내며, 그 로그인만 그 연결 동의에 쓸 수 있다(부록 M.3).
        boolean fromInteraction = body != null && body.containsKey("interactionUid");
        Map<String, String> in = strict(body, fromInteraction
                ? Set.of("loginId", "password", "interactionUid") : Set.of("loginId", "password"));
        if (fromInteraction && !INTERACTION_UID.matcher(in.get("interactionUid")).matches()) {
            throw new InvalidBodyException();
        }
        return switch (session.login(in.get("loginId"), in.get("password"), in.get("interactionUid"))) {
            case DevAiSessionService.LoginSuccess ok -> withCookie(HttpStatus.OK, accessBody(ok.access()),
                    cookie.issue(ok.refreshToken(), ok.refreshMaxAgeSeconds()));
            case DevAiSessionService.LoginInvalidInput ignored -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            case DevAiSessionService.LoginUnauthenticated ignored -> error(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
            // 로그인할 수 없는 이유는 응답에서 구분하지 않는다(RPL-627).
            case DevAiSessionService.LoginNotGranted ignored -> error(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
            case DevAiSessionService.LoginUnavailable ignored -> error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
        };
    }

    @PostMapping(value = REFRESH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> refresh(
            @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = DevAiRefreshCookie.NAME, required = false) String refreshCookie) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        return switch (session.refresh(refreshCookie)) {
            case DevAiSessionService.RefreshSuccess ok -> {
                // Google 세션에만 표시용 이메일을 더한다(부록 M.7.6). 이메일 세션의 응답은 그대로다.
                java.util.Map<String, Object> out = new java.util.LinkedHashMap<>(accessBody(ok.access()));
                if (ok.maskedEmail() != null) {
                    out.put("maskedEmail", ok.maskedEmail());
                }
                yield withCookie(HttpStatus.OK, out, cookie.issue(ok.refreshToken(), ok.refreshMaxAgeSeconds()));
            }
            case DevAiSessionService.RefreshInvalidGrant ignored -> error(HttpStatus.UNAUTHORIZED, "invalid_grant");
            case DevAiSessionService.RefreshNotGranted ignored -> error(HttpStatus.FORBIDDEN, "DEV_AI_NOT_GRANTED");
            case DevAiSessionService.RefreshUnavailable ignored -> error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
        };
    }

    /**
     * 현재 refresh family만 폐기한다. 이미 발급된 Access는 즉시 무효화되지 않고 만료(최대 30분)까지 유효하다.
     * 그래서 응답도 "refresh 세션을 닫았다"까지만 말하고 Access가 무효가 됐다고 하지 않는다.
     */
    @PostMapping(value = LOGOUT, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> logout(
            @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = DevAiRefreshCookie.NAME, required = false) String refreshCookie) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        return switch (session.logout(refreshCookie)) {
            case CLOSED -> withCookie(HttpStatus.OK,
                    Map.of("status", "refresh_session_closed",
                            "note", "issued access tokens remain valid until they expire"),
                    cookie.delete());
            // 폐기 여부를 모르면 쿠키를 지우지 않는다. 같은 쿠키로 다시 시도할 수 있어야 한다.
            case UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
        };
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, InvalidBodyException.class})
    ResponseEntity<Object> malformed(Exception ignored) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @ExceptionHandler({AccountStatusStoreException.class, RefreshFamilyStoreException.class})
    ResponseEntity<Object> storeUnavailable(RuntimeException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Object> unexpected(RuntimeException ignored) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "GENERAL_FAILURE");
    }

    /** 키 집합이 정확히 같고 모든 값이 문자열이어야 한다. 아니면 400. */
    private static Map<String, String> strict(Map<String, Object> body, Set<String> keys) {
        if (body == null || !keys.equals(body.keySet())) {
            throw new InvalidBodyException();
        }
        java.util.HashMap<String, String> out = new java.util.HashMap<>();
        for (String key : keys) {
            if (!(body.get(key) instanceof String text)) {
                throw new InvalidBodyException();
            }
            out.put(key, text);
        }
        return out;
    }

    private static Map<String, Object> accessBody(IssuedDevAiAccessToken access) {
        return Map.of("accessToken", access.value(), "tokenType", "Bearer",
                "expiresAt", DateTimeFormatter.ISO_INSTANT.format(access.expiresAt()));
    }

    private static ResponseEntity<Object> withCookie(HttpStatus status, Object body, String setCookie) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.SET_COOKIE, setCookie).body(body);
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return response(status, Map.of("error", code));
    }

    static final class InvalidBodyException extends RuntimeException {
        InvalidBodyException() {
            super("invalid body", null, false, false);
        }
    }
}
