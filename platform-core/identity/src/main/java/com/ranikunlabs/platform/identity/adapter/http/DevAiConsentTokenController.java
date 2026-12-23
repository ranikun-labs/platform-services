package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.DevAiScope;
import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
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
 * Issues the one-time G4 consent confirmation token for the consent screen (contract §10.2 G4, RPL-447).
 * The consent confirm route ({@link DevAiConsentConfirmController}) later consumes it, exactly once.
 *
 * <p>Mounted only when {@code platform.identity.dev-ai.consent-confirm.enabled=true}, the same flag as the confirm
 * route. Otherwise the route does not exist. The account comes from the Bearer token, never from the body. The
 * body must have exactly {@code clientId} and {@code interactionUid}. The Origin header must equal
 * {@code platform.identity.dev-ai.fe-origin} exactly. The token is returned once with {@code no-store}.
 */
@RestController
@ConditionalOnProperty(name = "platform.identity.dev-ai.consent-confirm.enabled", havingValue = "true")
final class DevAiConsentTokenController {

    static final String PATH = "/api/v1/auth/dev-ai/consent/token";

    private static final Set<String> REQUEST_FIELDS = Set.of("clientId", "interactionUid", "scope");
    private static final Pattern CLIENT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern OPAQUE = Pattern.compile("^[\\x21-\\x7e]{1,128}$");

    private final IdentityBridgeHandoffService handoffService;
    private final String feOrigin;
    private final DevAiConsentClients clients;

    DevAiConsentTokenController(
            IdentityBridgeHandoffService handoffService,
            @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin,
            org.springframework.core.env.Environment environment
    ) {
        this.clients = new DevAiConsentClients(environment);
        this.handoffService = Objects.requireNonNull(handoffService);
        this.feOrigin = feOrigin == null ? "" : feOrigin;
    }

    @PostMapping(PATH)
    ResponseEntity<Object> issue(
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
        // G5: 미등록 clientId·상한 초과 scope는 400(목록이 비어 있으면 모두 400).
        DevAiConsentClients.Client client = clients.require(request.clientId(), request.scope());
        String consentToken = handoffService.issueConsentToken(accountId, request.clientId(), request.interactionUid(), bearerSha256,
                request.scope(), DevAiConsentBearerFilter.loginOf(authentication));
        return response(HttpStatus.OK,
                new TokenResponse(consentToken, IdentityBridgeHandoffService.CONSENT_TOKEN_LIFETIME_SECONDS,
                        new ClientView(client.name(), request.scope())));
    }

    /** Exact, non-empty match only. A blank or wildcard configured origin matches nothing. */
    private boolean originMatches(String origin) {
        return !feOrigin.isEmpty() && !feOrigin.contains("*") && feOrigin.equals(origin);
    }

    @ExceptionHandler(HandoffFailureException.class)
    ResponseEntity<Object> refused(HandoffFailureException refused) {
        return switch (refused.reason()) {
            case ACCOUNT_NOT_ACTIVE, DEV_AI_NOT_GRANTED -> error(HttpStatus.FORBIDDEN, "DEV_AI_NOT_GRANTED");
            // 401이 아니다. 401이면 화면이 토큰 갱신으로 처리해 같은 거부를 되풀이할 수 있다(부록 M.3).
            case RECENT_LOGIN_REQUIRED -> error(HttpStatus.FORBIDDEN, "RECENT_LOGIN_REQUIRED");
            case CONNECT_CONFIRMATION_REQUIRED -> response(HttpStatus.FORBIDDEN,
                    new ErrorResponse("RECENT_LOGIN_REQUIRED", "connect_confirmation_required"));
            case INVALID_CLIENT, INVALID_INTERACTION, INVALID_SCOPE -> error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            default -> error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
        };
    }

    @ExceptionHandler(AccountStatusStoreException.class)
    ResponseEntity<Object> unavailable(AccountStatusStoreException ignored) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    /** Token store (Identity Redis) down: no token is handed out. Fail-closed (RPL-447). */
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
     * Parsed request. Unknown fields, missing fields, and malformed values are refused as {@code INVALID_REQUEST}
     * before any service call. The values are never echoed.
     */
    record Request(String clientId, String interactionUid, String scope) {

        static Request from(Map<String, Object> body) {
            if (body == null || !REQUEST_FIELDS.equals(body.keySet())) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT);
            }
            String clientId = string(body, "clientId");
            String interactionUid = string(body, "interactionUid");
            if (clientId == null || !CLIENT_ID.matcher(clientId).matches()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT);
            }
            if (interactionUid == null || !OPAQUE.matcher(interactionUid).matches()) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_INTERACTION);
            }
            // G5: only the canonical scope is accepted. It is refused, never normalized into another value.
            String scope = string(body, "scope");
            if (scope == null || !DevAiScope.isCanonical(scope)) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_SCOPE);
            }
            return new Request(clientId, interactionUid, scope);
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

    /** The consent token is a one-time secret. It is never logged and is masked in {@code toString}. */
    record TokenResponse(String consentToken, long expiresIn, ClientView client) {
        @Override
        public String toString() {
            return "TokenResponse[consentToken=<redacted>, expiresIn=" + expiresIn + "]";
        }
    }

    /**
     * G4 response {@code client}: the app name from the configured G5 client table and the normalized request scope.
     */
    record ClientView(String name, String scopes) {
    }

    /** @param reason 화면이 연결 확인 단계를 보여야 할 때만 있다(부록 M.3) */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record ErrorResponse(String error, String reason) {
    }
}
