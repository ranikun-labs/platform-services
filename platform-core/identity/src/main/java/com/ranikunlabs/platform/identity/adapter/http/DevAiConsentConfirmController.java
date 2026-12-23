package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.DevAiScope;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import org.springframework.beans.factory.annotation.Value;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Confirms the login consent and issues the login bridge handoff (contract §10.2 G2, RPL-447).
 *
 * <p>Mounted only when {@code platform.identity.dev-ai.consent-confirm.enabled=true}. Otherwise the route does
 * not exist. The account comes from the Bearer token, never from the body. The request must have exactly the
 * four contract fields. The Origin header must equal {@code platform.identity.dev-ai.fe-origin} exactly (CSRF
 * check, G4). Token consumption happens in the service.
 */
@RestController
@ConditionalOnProperty(name = "platform.identity.dev-ai.consent-confirm.enabled", havingValue = "true")
final class DevAiConsentConfirmController {

    static final String PATH = "/api/v1/auth/dev-ai/consent/confirm";

    private static final Set<String> REQUEST_FIELDS = Set.of("clientId", "interactionUid", "bindingHash", "consentToken", "scope");
    private static final Pattern CLIENT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern OPAQUE = Pattern.compile("^[\\x21-\\x7e]{1,128}$");
    private static final Pattern BINDING_HASH = Pattern.compile("^[0-9a-f]{64}$");

    private final IdentityBridgeHandoffService handoffService;
    private final String feOrigin;
    private final DevAiConsentClients clients;

    DevAiConsentConfirmController(
            IdentityBridgeHandoffService handoffService,
            @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin,
            org.springframework.core.env.Environment environment
    ) {
        this.clients = new DevAiConsentClients(environment);
        this.handoffService = Objects.requireNonNull(handoffService);
        this.feOrigin = feOrigin == null ? "" : feOrigin;
    }

    @PostMapping(PATH)
    ResponseEntity<Object> confirm(
            Authentication authentication,
            @RequestHeader(value = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody Map<String, Object> body
    ) {
        UUID accountId;
        try {
            accountId = UUID.fromString(authentication.getName());
        } catch (IllegalArgumentException unusableSubject) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        String bearerSha256 = BearerTokenBinding.bindingFor(authentication, authorization);
        if (bearerSha256 == null) {
            return error(HttpStatus.UNAUTHORIZED, "unauthorized");
        }
        if (!originMatches(origin)) {
            return error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
        }
        Request request = Request.from(body);
        // G5: 확정 때도 clientId를 표에서 다시 확인하고 scope 상한을 다시 본다(실패하면 400).
        clients.require(request.clientId(), request.scope());
        HandoffGrant grant = handoffService.createHandoff(accountId, request.clientId(), request.interactionUid(),
                request.bindingHash(), request.consentToken(), bearerSha256,
                request.scope(), DevAiConsentBearerFilter.loginOf(authentication),
                DevAiConsentBearerFilter.issuedAtOf(authentication));
        return response(HttpStatus.OK, new ConfirmResponse(grant.nonce(), grant.expiresAt()));
    }

    /** Exact, non-empty match only. A blank or wildcard configured origin matches nothing. */
    private boolean originMatches(String origin) {
        return !feOrigin.isEmpty() && !feOrigin.contains("*") && feOrigin.equals(origin);
    }

    @ExceptionHandler(HandoffFailureException.class)
    ResponseEntity<Object> refused(HandoffFailureException refused) {
        return switch (refused.reason()) {
            case ACCOUNT_NOT_ACTIVE, DEV_AI_NOT_GRANTED -> error(HttpStatus.FORBIDDEN, "DEV_AI_NOT_GRANTED");
            // Bearer 필터의 폐기 시각 거부와 같은 응답이다(부록 P.6).
            case ACCESS_REVOKED -> error(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
            // 401이 아니다. 401이면 화면이 토큰 갱신으로 처리해 같은 거부를 되풀이할 수 있다(부록 M.3).
            case RECENT_LOGIN_REQUIRED -> error(HttpStatus.FORBIDDEN, "RECENT_LOGIN_REQUIRED");
            case CONNECT_CONFIRMATION_REQUIRED -> response(HttpStatus.FORBIDDEN,
                    new ErrorResponse("RECENT_LOGIN_REQUIRED", "connect_confirmation_required"));
            case CONSENT_TOKEN_INVALID -> error(HttpStatus.FORBIDDEN, "CSRF_INVALID");
            case CONSENT_TOKEN_EXPIRED -> error(HttpStatus.GONE, "EXPIRED");
            // After the token is consumed, a failure is a server error. A 503 would invite a retry that gets 403 (RPL-447 F5).
            // 시계 검사는 소비 전과 후가 같은 코드다(G2 오류 표).
            case NONCE_COLLISION, HANDOFF_STORE_FAILED, CLOCK_UNRELIABLE -> error(HttpStatus.INTERNAL_SERVER_ERROR, "GENERAL_FAILURE");
            case INVALID_CLIENT, INVALID_BINDING, INVALID_INTERACTION, INVALID_SCOPE, INVALID_DISCONNECT_KEY, DISCONNECT_DISABLED ->
                    error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        };
    }

    @ExceptionHandler(AccountStatusStoreException.class)
    ResponseEntity<Object> unavailable(AccountStatusStoreException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    /** Token store (Identity Redis) down: nothing was consumed or written. Fail-closed (RPL-447). */
    @ExceptionHandler(ConsentConfirmTokenStoreUnavailableException.class)
    ResponseEntity<Object> tokenStoreUnavailable(ConsentConfirmTokenStoreUnavailableException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Object> malformed(HttpMessageNotReadableException ignored) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return response(status, new ErrorResponse(code, null));
    }

    /**
     * Parsed request. Unknown fields, missing fields, non-string values, and malformed formats are all refused
     * as {@code INVALID_REQUEST} before any service call. The values are secrets or bindings and are never echoed.
     */
    record Request(String clientId, String interactionUid, String bindingHash, String consentToken,
                   String scope) {

        static Request from(Map<String, Object> body) {
            if (body == null || !REQUEST_FIELDS.equals(body.keySet())) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT);
            }
            String clientId = string(body, "clientId");
            String interactionUid = string(body, "interactionUid");
            String bindingHash = string(body, "bindingHash");
            String consentToken = string(body, "consentToken");
            if (clientId == null || !CLIENT_ID.matcher(clientId).matches()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT);
            }
            if (interactionUid == null || !OPAQUE.matcher(interactionUid).matches()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_INTERACTION);
            }
            if (bindingHash == null || !BINDING_HASH.matcher(bindingHash).matches()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_BINDING);
            }
            if (consentToken == null || consentToken.isEmpty()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.CONSENT_TOKEN_INVALID);
            }
            // G5: non-canonical or empty scope is refused (400 INVALID_REQUEST), never repaired.
            String scope = string(body, "scope");
            if (scope == null || !DevAiScope.isCanonical(scope)) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_SCOPE);
            }
            return new Request(clientId, interactionUid, bindingHash, consentToken, scope);
        }

        private static String string(Map<String, Object> body, String key) {
            Object value = body.get(key);
            return value instanceof String s ? s : null;
        }

        @Override
        public String toString() {
            return "Request[redacted]";
        }
    }

    /** The nonce is a one-time secret. It is never logged and is masked in {@code toString}. */
    record ConfirmResponse(String nonce, long expiresAt) {
        @Override
        public String toString() {
            return "ConfirmResponse[nonce=<redacted>, expiresAt=" + expiresAt + "]";
        }
    }

    /** @param reason 화면이 연결 확인 단계를 보여야 할 때만 있다(부록 M.3) */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record ErrorResponse(String error, String reason) {
    }
}
