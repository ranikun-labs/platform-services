package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Google 가입 확인 화면의 세 경로(부록 O.4·O.5): 조회, 확인, 해제 전용 Access. 대기는 {@link #COOKIE}로만 찾는다.
 *
 * <p>Origin이 설정된 FE Origin과 정확히 같아야 한다. 쿠키만으로는 통과하지 못한다. Origin 검사가 본문 해석보다 먼저라서 본문은 원문으로
 * 받아 여기서 해석한다. 모든 응답은 no-store이고, 전체 이메일, sub, 쿠키 값은 싣지 않는다.
 */
@RestController
public class DevAiGoogleSignupController {

    public static final String VIEW = "/api/v1/auth/dev-ai/google/signup";
    public static final String CONFIRM = "/api/v1/auth/dev-ai/google/signup/confirm";
    public static final String DISCONNECT_ACCESS = "/api/v1/auth/dev-ai/google/signup/disconnect-access";
    public static final String COOKIE = "__Secure-devai_google_signup";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final GoogleSignupService service;
    private final DevAiOriginPolicy origins;
    private final DevAiRefreshCookie refreshCookie;

    public DevAiGoogleSignupController(GoogleSignupService service, DevAiOriginPolicy origins, DevAiRefreshCookie refreshCookie) {
        this.service = Objects.requireNonNull(service);
        this.origins = Objects.requireNonNull(origins);
        this.refreshCookie = Objects.requireNonNull(refreshCookie);
    }

    /** 대기 쿠키. SameSite=Strict이고 확인 경로에만 간다. */
    static String cookie(String value, long maxAgeSeconds) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(true).sameSite("Strict")
                .path(DevAiGoogleController.STATE_COOKIE_PATH).maxAge(Duration.ofSeconds(maxAgeSeconds)).build().toString();
    }

    @GetMapping(VIEW)
    ResponseEntity<Object> view(@RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                @CookieValue(name = COOKIE, required = false) String cookie) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        return service.view(cookie).map(view -> response(HttpStatus.OK, Map.of(
                        "kind", view.kind() == Kind.SIGNUP ? "signup" : "terms",
                        "maskedEmail", view.maskedEmail(), "termsVersion", view.termsVersion(),
                        "ageRequired", view.ageRequired(), "expiresIn", view.expiresIn()), null))
                .orElseGet(() -> error(HttpStatus.GONE, "SIGNUP_EXPIRED"));
    }

    @PostMapping(value = CONFIRM, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> confirm(@RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                   @CookieValue(name = COOKIE, required = false) String cookie,
                                   @RequestBody(required = false) String raw) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        DevAiAgreementBody body = DevAiAgreementBody.from(parse(raw, DevAiAgreementBody.FIELDS));
        return switch (service.confirm(cookie, body.ageConfirmed(), body.termsAgreed(), body.termsVersion(), body.privacyNoticeVersion())) {
            case GoogleSignupService.Confirmed ok -> {
                Map<String, Object> out = accessBody(ok.access());
                putEntry(out, ok.entry());
                HttpHeaders cookies = new HttpHeaders();
                cookies.add(HttpHeaders.SET_COOKIE, refreshCookie.issue(ok.refreshToken(), ok.refreshMaxAgeSeconds()));
                cookies.add(HttpHeaders.SET_COOKIE, cookie("", 0));
                yield response(HttpStatus.OK, out, cookies);
            }
            case GoogleSignupService.ConsentRequired ignored -> error(HttpStatus.BAD_REQUEST, "SIGNUP_CONSENT_REQUIRED");
            case GoogleSignupService.TermsChanged ignored -> error(HttpStatus.CONFLICT, "TERMS_CHANGED");
            case GoogleSignupService.Expired ignored -> error(HttpStatus.GONE, "SIGNUP_EXPIRED");
            case GoogleSignupService.EmailInUse inUse -> {
                Map<String, Object> out = new LinkedHashMap<>(Map.of("error", "email_in_use"));
                putEntry(out, inUse.entry());
                yield response(HttpStatus.CONFLICT, out, null);
            }
            case GoogleSignupService.TakeoverRefused ignored -> error(HttpStatus.CONFLICT, "general_error");
            case GoogleSignupService.NotGranted ignored -> error(HttpStatus.FORBIDDEN, "not_granted");
            case GoogleSignupService.Unavailable ignored -> error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
        };
    }

    @PostMapping(value = DISCONNECT_ACCESS, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> disconnectAccess(@RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                            @CookieValue(name = COOKIE, required = false) String cookie,
                                            @RequestBody(required = false) String raw) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        parse(raw, Set.of());
        return service.disconnectAccess(cookie)
                .map(grant -> grant.access() == null ? error(HttpStatus.FORBIDDEN, "not_granted")
                        : response(HttpStatus.OK, accessBody(grant.access()), null))
                .orElseGet(() -> error(HttpStatus.GONE, "SIGNUP_EXPIRED"));
    }

    /** JSON 객체이고 아는 필드만 있어야 한다. */
    private static Map<String, Object> parse(String raw, Set<String> fields) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = raw == null ? null : JSON.readValue(raw, Map.class);
            if (body == null || !fields.containsAll(body.keySet())) {
                throw new DevAiAuthController.InvalidBodyException();
            }
            return body;
        } catch (JacksonException malformed) {
            throw new DevAiAuthController.InvalidBodyException();
        }
    }

    private static Map<String, Object> accessBody(IssuedDevAiAccessToken access) {
        return new LinkedHashMap<>(Map.of("accessToken", access.value(), "tokenType", "Bearer",
                "expiresAt", DateTimeFormatter.ISO_INSTANT.format(access.expiresAt())));
    }

    /** 연결 중이었으면 시작할 때 저장한 진입값 네 개를 그대로 돌려준다. */
    private static void putEntry(Map<String, Object> out, ConsentEntry entry) {
        if (entry != null) {
            out.put("entry", Map.of("clientId", entry.clientId(), "interactionUid", entry.interactionUid(),
                    "bindingHash", entry.bindingHash(), "scope", entry.scope()));
        }
    }

    @ExceptionHandler(DevAiAuthController.InvalidBodyException.class)
    ResponseEntity<Object> malformed(RuntimeException ignored) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @ExceptionHandler(AccountStatusStoreException.class)
    ResponseEntity<Object> unavailable(RuntimeException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Object> unexpected(RuntimeException ignored) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "GENERAL_FAILURE");
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return response(status, Map.of("error", code), null);
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body, HttpHeaders extra) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").headers(extra).body(body);
    }
}
