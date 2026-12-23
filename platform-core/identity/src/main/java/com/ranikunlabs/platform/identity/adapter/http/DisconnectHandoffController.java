package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Starts a Dev AI connection disconnect (contract §10.2.b steps 2 and 3). It issues the one-time
 * {@code purpose = disconnect} handoff and returns the raw nonce once. The consume side is the OAuth Lambda,
 * which is outside this repository.
 *
 * <p>Mounted only when {@code platform.identity.disconnect.enabled=true}; otherwise the route does not exist.
 * It sits under {@code /api/v1/auth/**}, so the Identity security chain requires a verified Bearer token and
 * the account comes from that token, never from the body. The chain disables CSRF because Bearer in the
 * {@code Authorization} header is not an ambient credential (existing Identity policy).
 */
@RestController
@ConditionalOnProperty(name = "platform.identity.disconnect.enabled", havingValue = "true")
final class DisconnectHandoffController {

    static final String PATH = "/api/v1/auth/dev-ai/disconnect/handoff";

    private final IdentityBridgeHandoffService handoffService;

    DisconnectHandoffController(IdentityBridgeHandoffService handoffService) {
        this.handoffService = handoffService;
    }

    @PostMapping(PATH)
    ResponseEntity<Object> start(Authentication authentication, @RequestBody DisconnectRequest request) {
        UUID accountId;
        try {
            accountId = UUID.fromString(authentication.getName());
        } catch (IllegalArgumentException unusableSubject) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        HandoffGrant grant = handoffService.createDisconnectHandoff(accountId, request.clientId(),
                request.disconnectKey(), request.bindingHash(), request.interactionUid(), DevAiConsentBearerFilter.loginOf(authentication));
        return response(HttpStatus.OK, new DisconnectResponse(grant.nonce(), grant.expiresAt()));
    }

    @ExceptionHandler(HandoffFailureException.class)
    ResponseEntity<Object> refused(HandoffFailureException refused) {
        return switch (refused.reason()) {
            case DISCONNECT_DISABLED -> error(HttpStatus.NOT_FOUND, "not_found");
            case ACCOUNT_NOT_ACTIVE -> error(HttpStatus.FORBIDDEN, "forbidden");
            // 401이 아니다. 401이면 화면이 토큰 갱신으로 처리해 같은 거부를 되풀이할 수 있다(부록 M.7.6).
            case RECENT_LOGIN_REQUIRED -> error(HttpStatus.FORBIDDEN, "RECENT_LOGIN_REQUIRED");
            case NONCE_COLLISION -> error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
            default -> error(HttpStatus.BAD_REQUEST, "invalid_request");
        };
    }

    @ExceptionHandler(AccountStatusStoreException.class)
    ResponseEntity<Object> unavailable(AccountStatusStoreException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Object> malformed(HttpMessageNotReadableException ignored) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request");
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return response(status, new ErrorResponse(code));
    }

    record DisconnectRequest(String clientId, String disconnectKey, String bindingHash, String interactionUid) {
        @Override public String toString() { return "DisconnectRequest[redacted]"; }
    }

    /** The nonce is a one-time secret. It is never logged and is masked in {@code toString}. */
    record DisconnectResponse(String nonce, long expiresAt) {
        @Override public String toString() { return "DisconnectResponse[nonce=<redacted>, expiresAt=" + expiresAt + "]"; }
    }

    record ErrorResponse(String error) {
    }
}
