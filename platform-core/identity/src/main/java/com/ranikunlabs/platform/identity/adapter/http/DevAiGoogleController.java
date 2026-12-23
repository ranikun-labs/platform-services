package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Callback;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConfirmRequired;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Failed;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Started;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.core.DevAiScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Dev AI "Google로 계속" HTTP 어댑터(RPL-557). GET 두 개뿐이다. 둘 다 브라우저 최상위 이동으로 들어온다.
 *
 * <p>start: 동의 진입값을 기존 FE 규칙(clientId 표, scope 정규형, interactionUid·bindingHash 형식)으로 검증한 뒤 Google로 302.
 * callback: 결과와 상관없이 state 결합 쿠키를 지우고, FE 완료 경로로 302한다. 성공이면 refresh 쿠키를 함께 심는다.
 * 실패 코드는 FE 쿼리 {@code error}로만 전달한다. 원문 code·state·토큰은 응답과 로그에 싣지 않는다.
 */
@RestController
public class DevAiGoogleController {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiGoogleController.class);

    public static final String START = "/api/v1/auth/dev-ai/google/start";
    public static final String CALLBACK = "/api/v1/auth/dev-ai/google/callback";
    public static final String STATE_COOKIE = "__Secure-devai_google_state";
    static final String STATE_COOKIE_PATH = "/api/v1/auth/dev-ai/google";
    static final String COMPLETE_PATH = "/login/google/complete";
    static final String CONFIRM_PATH = "/login/google/confirm";
    static final long STATE_COOKIE_MAX_AGE_SECONDS = GoogleOidcLoginService.STATE_TTL_SECONDS;

    private static final Set<String> ENTRY_FIELDS = Set.of("clientId", "interactionUid", "bindingHash", "scope");
    private static final Pattern CLIENT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern OPAQUE = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Pattern BINDING_HASH = Pattern.compile("^[0-9a-f]{64}$");

    private final GoogleOidcLoginService service;
    private final DevAiConsentClients clients;
    private final DevAiRefreshCookie refreshCookie;
    private final String feOrigin;

    public DevAiGoogleController(GoogleOidcLoginService service, DevAiConsentClients clients,
                                 DevAiRefreshCookie refreshCookie, String feOrigin) {
        this.service = Objects.requireNonNull(service);
        this.clients = Objects.requireNonNull(clients);
        this.refreshCookie = Objects.requireNonNull(refreshCookie);
        this.feOrigin = feOrigin == null ? "" : feOrigin;
    }

    /**
     * 동의 진입값 규칙(기존 로그인 진입과 같다): 네 값(clientId·interactionUid·bindingHash·scope)이 모두 있거나 모두 없어야 한다.
     * 모르는 이름, 같은 이름의 중복 값, 형식 위반은 400이다. scope는 정규형이어야 하고 client 표의 상한 안이어야 한다.
     * 모두 없으면 웹 로그인 진입이다(동의 진입 없음, prompt=select_account만).
     */
    @GetMapping(START)
    ResponseEntity<Object> start(@RequestParam MultiValueMap<String, String> params) {
        for (String name : params.keySet()) {
            if (!ENTRY_FIELDS.contains(name) || params.get(name) == null || params.get(name).size() != 1) {
                return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            }
        }
        ConsentEntry entry = null;
        if (!params.isEmpty()) {
            String clientId = params.getFirst("clientId");
            String interactionUid = params.getFirst("interactionUid");
            String bindingHash = params.getFirst("bindingHash");
            String scope = params.getFirst("scope");
            if (clientId == null || !CLIENT_ID.matcher(clientId).matches()
                    || interactionUid == null || !OPAQUE.matcher(interactionUid).matches()
                    || bindingHash == null || !BINDING_HASH.matcher(bindingHash).matches()
                    || scope == null || !DevAiScope.isCanonical(scope)) {
                return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            }
            try {
                clients.require(clientId, scope);
            } catch (HandoffFailureException refused) {
                return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            }
            entry = new ConsentEntry(clientId, interactionUid, bindingHash, scope);
        }
        Started started;
        try {
            started = service.start(entry);
        } catch (AccountStatusStoreException unavailable) {
            // 계약 L.7: 저장소 장애는 503 temporarily_unavailable이다. 값·예외 내용은 싣지 않는다.
            LOG.warn("google start unavailable: exception={}", unavailable.getClass().getSimpleName());
            return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.LOCATION, started.authorizationUrl())
                .header(HttpHeaders.SET_COOKIE, stateCookie(started.bindingCookie(), STATE_COOKIE_MAX_AGE_SECONDS))
                .build();
    }

    @GetMapping(CALLBACK)
    ResponseEntity<Object> callback(
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "error", required = false) String googleError,
            @CookieValue(name = STATE_COOKIE, required = false) String bindingCookie) {
        Callback result;
        try {
            result = service.complete(code, state, googleError, bindingCookie);
        } catch (RuntimeException unexpected) {
            // 사유 코드와 예외 클래스명만 남긴다(메시지·값·토큰은 싣지 않는다). 같은 흐름을 다시 시작할 수 있게 일반 실패로 돌린다.
            LOG.warn("google callback unexpected: reason=general_error exception={}", unexpected.getClass().getSimpleName());
            result = new Failed(GoogleOidcLoginService.GENERAL_ERROR, null);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.SET_COOKIE, stateCookie("", 0));
        if (result instanceof Succeeded ok) {
            headers.add(HttpHeaders.SET_COOKIE, refreshCookie.issue(ok.refreshToken(), ok.refreshMaxAgeSeconds()));
            return redirect(completeUrl(ok.entry(), null), headers);
        }
        if (result instanceof ConfirmRequired confirm) {
            // 주소에는 결과값만 넣는다. 이메일이나 대기 식별자는 넣지 않는다.
            headers.add(HttpHeaders.SET_COOKIE, DevAiGoogleSignupController.cookie(confirm.pendingCookie(), GoogleSignupService.PENDING_SECONDS));
            return redirect(feOrigin + CONFIRM_PATH + "?result=" + (confirm.newAccount() ? "signup_confirm" : "terms_confirm"), headers);
        }
        Failed failed = (Failed) result;
        return redirect(completeUrl(failed.entry(), failed.errorCode()), headers);
    }

    /** feOrigin이 비어 있으면 설정이 잘못된 것이다. 기동 검사가 먼저 막는다. 파라미터 순서는 고정이다. */
    private String completeUrl(ConsentEntry entry, String errorCode) {
        java.util.List<String> pairs = new java.util.ArrayList<>();
        if (entry != null) {
            pairs.add("clientId=" + encode(entry.clientId()));
            pairs.add("interactionUid=" + encode(entry.interactionUid()));
            pairs.add("bindingHash=" + encode(entry.bindingHash()));
            pairs.add("scope=" + encode(entry.scope()));
        }
        if (errorCode != null) {
            pairs.add("error=" + encode(errorCode));
        }
        return feOrigin + COMPLETE_PATH + "?" + String.join("&", pairs);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String stateCookie(String value, long maxAgeSeconds) {
        return ResponseCookie.from(STATE_COOKIE, value)
                .httpOnly(true).secure(true).sameSite("Lax").path(STATE_COOKIE_PATH)
                .maxAge(Duration.ofSeconds(maxAgeSeconds)).build().toString();
    }

    private static ResponseEntity<Object> redirect(String location, HttpHeaders extra) {
        extra.set(HttpHeaders.LOCATION, location);
        extra.setCacheControl(CacheControl.noStore());
        extra.set(HttpHeaders.PRAGMA, "no-cache");
        extra.set("Referrer-Policy", "no-referrer");
        return ResponseEntity.status(HttpStatus.FOUND).headers(extra).build();
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer")
                .body(Map.of("error", code));
    }
}
