package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dev AI 비밀번호 재설정 요청·확인(인증 계약 부록 P.2). Bearer와 쿠키를 쓰지 않고, 승인 Origin과 정확히 같은 요청만 받는다.
 * 요청 값은 응답과 로그에 싣지 않는다. {@link DevAiPasswordResetHttpConfiguration}이 Bean으로 만든다.
 */
@RestController
public class DevAiPasswordResetController {

    public static final String REQUEST = "/api/v1/auth/dev-ai/password-reset/request";
    public static final String CONFIRM = "/api/v1/auth/dev-ai/password-reset/confirm";

    private final DevAiPasswordResetService service;
    private final DevAiOriginPolicy origins;

    public DevAiPasswordResetController(DevAiPasswordResetService service, DevAiOriginPolicy origins) {
        this.service = Objects.requireNonNull(service);
        this.origins = Objects.requireNonNull(origins);
    }

    @PostMapping(value = REQUEST, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> request(@RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                   @RequestBody Map<String, Object> body) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        if (!hasExactly(body, Set.of("email"))) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return switch (service.request((String) body.get("email"))) {
            case ACCEPTED -> response(HttpStatus.ACCEPTED, Map.of("status", "accepted"));
            case INVALID_INPUT -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        };
    }

    @PostMapping(value = CONFIRM, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Object> confirm(@RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
                                   @RequestBody Map<String, Object> body) {
        if (!origins.permits(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        if (!hasExactly(body, Set.of("email", "code", "newPassword"))) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        return switch (service.confirm((String) body.get("email"), (String) body.get("code"), (String) body.get("newPassword"))) {
            case DevAiPasswordResetService.Changed changed -> response(HttpStatus.OK,
                    Map.of("status", "password_changed", "loginAvailableAfter", changed.loginAvailableAfter()));
            case DevAiPasswordResetService.Rejected ignored -> error(HttpStatus.FORBIDDEN, "CODE_INVALID");
            case DevAiPasswordResetService.InvalidInput ignored -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        };
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Object> malformed(Exception ignored) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @ExceptionHandler(AccountStatusStoreException.class)
    ResponseEntity<Object> unavailable(Exception ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable");
    }

    private static boolean hasExactly(Map<String, Object> body, Set<String> keys) {
        return keys.equals(body.keySet()) && body.values().stream().allMatch(String.class::isInstance);
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return response(status, Map.of("error", code));
    }
}
