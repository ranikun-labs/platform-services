package com.ranikunlabs.platform.identity.adapter.enrollment;

import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.CarelogEnrollment;
import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentConflictException;
import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentDetails;
import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Objects;
import java.util.UUID;

/** Product enrollment over an independently authenticated, idempotent endpoint. */
public final class CarelogEnrollmentHttpAdapter implements CarelogEnrollment {
    private static final Logger log = LoggerFactory.getLogger(CarelogEnrollmentHttpAdapter.class);
    static final String PATH = "/api/v1/internal/v1/identity/carelog/enrollments/{accountId}";
    private final RestClient client;
    private final String credential;

    public CarelogEnrollmentHttpAdapter(RestClient client, String credential) {
        this.client = Objects.requireNonNull(client);
        if (credential == null || credential.isBlank() || credential.length() < 32
                || credential.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("enrollment credential must be a nonblank bearer token");
        }
        this.credential = credential;
    }

    @Override
    public void ensureEnrolled(UUID accountId, EnrollmentDetails details)
            throws EnrollmentUnavailableException, EnrollmentConflictException {
        if (accountId == null || details == null) throw new EnrollmentUnavailableException();
        try {
            Result result = client.put().uri(PATH, accountId)
                    .headers(headers -> headers.setBearerAuth(credential))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(details)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 409) return Result.CONFLICT;
                        if (status != 201) {
                            logFailure("status", String.valueOf(status), null);
                            return Result.UNAVAILABLE;
                        }
                        try {
                            if (response.getBody().read() == -1) return Result.SUCCESS;
                            logFailure("other", "201", null);
                            return Result.UNAVAILABLE;
                        } catch (IOException exception) {
                            logFailure(reasonOf(exception), "-", exception);
                            return Result.UNAVAILABLE;
                        }
                    });
            if (result == Result.CONFLICT) throw new EnrollmentConflictException();
            if (result != Result.SUCCESS) throw new EnrollmentUnavailableException();
        } catch (EnrollmentConflictException | EnrollmentUnavailableException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            // RestClient wraps transport failures; classify by the underlying cause when present.
            Throwable cause = exception instanceof ResourceAccessException && exception.getCause() != null
                    ? exception.getCause() : exception;
            logFailure(reasonOf(cause), "-", cause);
            // Deliberately exclude response text, request data, and token from propagated errors.
            throw new EnrollmentUnavailableException();
        }
    }

    /**
     * Logs one WARN per failed enrollment call. Only the reason class, HTTP status code, and exception
     * simple name are recorded: no token, accountId, URL, body, email, or exception message (which may
     * contain hostnames).
     */
    private static void logFailure(String reason, String status, Throwable exception) {
        String exceptionName = exception == null ? "-" : exception.getClass().getSimpleName();
        log.warn("carelog_enrollment_failed reason={} status={} exception={}", reason, status, exceptionName);
    }

    private static String reasonOf(Throwable throwable) {
        if (throwable instanceof SocketTimeoutException) return "timeout";
        if (throwable instanceof SSLException) return "tls";
        if (throwable instanceof ConnectException
                || throwable instanceof UnknownHostException
                || throwable instanceof NoRouteToHostException) return "connect";
        if (throwable instanceof IOException) return "io";
        return "other";
    }

    private enum Result { SUCCESS, CONFLICT, UNAVAILABLE }
}
