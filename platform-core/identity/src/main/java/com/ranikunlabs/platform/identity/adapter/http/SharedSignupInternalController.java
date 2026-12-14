package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.signup.SharedSignupException;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.Reservation;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService.SignupState;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Beta to Identity internal API for shared signup (contract §3.11.7, D-2). Mounted only when
 * {@code platform.identity.shared-signup.enabled=true}, and only behind the Beta service credential filter.
 * The Gateway refuses {@code /api/v1/internal/**} on every public route.
 *
 * <p>Bodies carry the owner's email so Identity can compute the owner binding; it is never stored, logged, or
 * echoed. Failures use fixed messages and never say which field differed.
 */
@RestController
final class SharedSignupInternalController {

    static final String BASE_PATH = "/api/v1/internal/shared-signup";
    static final String RESERVE_PATH = BASE_PATH + "/reservations";
    static final String REISSUE_PATH = BASE_PATH + "/reissue";
    static final String STATE_PATH = BASE_PATH + "/state";

    private final SharedSignupService service;

    SharedSignupInternalController(SharedSignupService service) {
        this.service = service;
    }

    @PostMapping(RESERVE_PATH)
    ResponseEntity<?> reserve(@RequestBody ReserveRequest request) {
        Reservation reservation = service.reserveSignup(request.applicationId(), request.ownerEmail(),
                request.ticketHash(), parseInstant(request.ticketExpiresAt()),
                request.generation() == null ? 0 : request.generation());
        return ok(ReservationResponse.of(reservation));
    }

    @PostMapping(REISSUE_PATH)
    ResponseEntity<?> reissue(@RequestBody ReissueRequest request) {
        if (request.generation() == null) {
            throw new SharedSignupException(SharedSignupException.Reason.INVALID_REQUEST);
        }
        Reservation reservation = service.reissueTicket(request.applicationId(), request.ownerEmail(),
                request.generation(), request.ticketHash(), parseInstant(request.ticketExpiresAt()));
        return ok(ReservationResponse.of(reservation));
    }

    @PostMapping(STATE_PATH)
    ResponseEntity<?> state(@RequestBody StateRequest request) {
        SignupState state = service.getSignupState(request.applicationId(), request.ownerEmail());
        return ok(new StateResponse(state.kind().name().toLowerCase(Locale.ROOT),
                state.accountId() == null ? null : state.accountId().toString()));
    }

    @ExceptionHandler(SharedSignupException.class)
    ResponseEntity<ErrorResponse> refused(SharedSignupException refused) {
        return switch (refused.reason()) {
            case INVALID_REQUEST -> error(HttpStatus.BAD_REQUEST, "invalid_request");
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "not_found");
            case CONFLICT -> error(HttpStatus.CONFLICT, "conflict");
            case EXPIRED -> error(HttpStatus.GONE, "expired");
            case UNAVAILABLE -> error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
        };
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
    ResponseEntity<ErrorResponse> malformed(Exception ignored) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request");
    }

    private static Instant parseInstant(String value) {
        if (value == null) {
            throw new SharedSignupException(SharedSignupException.Reason.INVALID_REQUEST);
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException malformed) {
            throw new SharedSignupException(SharedSignupException.Reason.INVALID_REQUEST);
        }
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache").body(body);
    }

    private static ResponseEntity<ErrorResponse> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").body(new ErrorResponse(code));
    }

    record ReserveRequest(String applicationId, String ownerEmail, String ticketHash,
                          String ticketExpiresAt, Integer generation) {
        @Override public String toString() { return "ReserveRequest[redacted]"; }
    }

    record ReissueRequest(String applicationId, String ownerEmail, Integer generation,
                          String ticketHash, String ticketExpiresAt) {
        @Override public String toString() { return "ReissueRequest[redacted]"; }
    }

    record StateRequest(String applicationId, String ownerEmail) {
        @Override public String toString() { return "StateRequest[redacted]"; }
    }

    record ReservationResponse(int generation, String ticketHash, String ticketExpiresAt) {
        static ReservationResponse of(Reservation reservation) {
            return new ReservationResponse(reservation.generation(), reservation.ticketHash(),
                    reservation.ticketExpiresAt().toString());
        }
    }

    /** {@code accountId} is present only when {@code state} is {@code completed}. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record StateResponse(String state, String accountId) {
    }

    record ErrorResponse(String error) {
    }
}
