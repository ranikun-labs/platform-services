package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService.AlreadyVerified;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService.Refused;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService.Sent;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService.Verified;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Google 로그인 이용자의 연결 확인 코드 요청과 확인(부록 M.7.4). 동의 경로와 Google 로그인이 모두 켜졌을 때만 등록된다.
 * 계정, 로그인 방법, 로그인 시각은 검증된 Access에서만 읽는다. 받는 주소는 요청에서 받지 않는다.
 */
@RestController
@ConditionalOnExpression("${platform.identity.dev-ai.consent-confirm.enabled:false} and ${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
final class DevAiConnectCodeController {

    static final String REQUEST = "/api/v1/auth/dev-ai/consent/email-code/request";
    static final String CONFIRM = "/api/v1/auth/dev-ai/consent/email-code/confirm";

    private static final Pattern CLIENT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern OPAQUE = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Pattern CODE = Pattern.compile("^[0-9]{6}$");

    private final DevAiConnectCodeService service;
    private final String feOrigin;
    private final DevAiConsentClients clients;

    DevAiConnectCodeController(DevAiConnectCodeService service, @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin,
                               Environment environment) {
        this.service = Objects.requireNonNull(service);
        this.feOrigin = feOrigin;
        this.clients = new DevAiConsentClients(environment);
    }

    @PostMapping(REQUEST)
    ResponseEntity<Object> request(Authentication authentication, @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                   @RequestBody Map<String, Object> body) {
        if (!originMatches(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        if (!body.keySet().equals(Set.of("clientId", "interactionUid"))) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        String clientId = text(body, "clientId", CLIENT_ID);
        String interactionUid = text(body, "interactionUid", OPAQUE);
        String appName = clients.requireName(clientId);
        return switch (service.request(UUID.fromString(authentication.getName()), DevAiConsentBearerFilter.loginOf(authentication),
                clientId, interactionUid, appName)) {
            case Sent sent -> respond(HttpStatus.OK, sent);
            case AlreadyVerified ignored -> respond(HttpStatus.OK, Map.of("verified", true));
            case Refused refused -> refused(refused);
        };
    }

    @PostMapping(CONFIRM)
    ResponseEntity<Object> confirm(Authentication authentication, @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                   @RequestBody Map<String, Object> body) {
        if (!originMatches(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        if (!body.keySet().equals(Set.of("clientId", "interactionUid", "code"))) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        String clientId = text(body, "clientId", CLIENT_ID);
        String interactionUid = text(body, "interactionUid", OPAQUE);
        String code = text(body, "code", CODE);
        clients.requireName(clientId);
        return switch (service.confirm(UUID.fromString(authentication.getName()), DevAiConsentBearerFilter.loginOf(authentication),
                clientId, interactionUid, code)) {
            case Verified ignored -> respond(HttpStatus.OK, Map.of("verified", true));
            case Refused refused -> refused(refused);
        };
    }

    private static ResponseEntity<Object> refused(Refused refused) {
        return switch (refused) {
            case RECENT_LOGIN_REQUIRED -> error(HttpStatus.FORBIDDEN, "RECENT_LOGIN_REQUIRED");
            case RESTART_REQUIRED -> error(HttpStatus.CONFLICT, "CONNECT_RESTART_REQUIRED");
            case CODE_INVALID -> error(HttpStatus.FORBIDDEN, "CODE_INVALID");
            case LIMITED -> error(HttpStatus.TOO_MANY_REQUESTS, "CODE_LIMITED");
            case UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
        };
    }

    private boolean originMatches(String origin) {
        return !feOrigin.isEmpty() && !feOrigin.contains("*") && feOrigin.equals(origin);
    }

    /** 문자열이 아니거나 형식이 다르면 400이다. 값은 응답이나 로그에 싣지 않는다. */
    private static String text(Map<String, Object> body, String name, Pattern format) {
        if (body.get(name) instanceof String value && format.matcher(value).matches()) {
            return value;
        }
        throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT);
    }

    @ExceptionHandler({HandoffFailureException.class, HttpMessageNotReadableException.class})
    ResponseEntity<Object> malformed(Exception ignored) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @ExceptionHandler({AccountStatusStoreException.class, IllegalStateException.class})
    ResponseEntity<Object> unavailable(RuntimeException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return respond(status, Map.of("error", code));
    }

    private static ResponseEntity<Object> respond(HttpStatus status, Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }
}
