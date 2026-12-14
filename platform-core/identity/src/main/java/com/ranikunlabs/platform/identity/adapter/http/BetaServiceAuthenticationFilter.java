package com.ranikunlabs.platform.identity.adapter.http;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Authenticates the Beta service for {@code /api/v1/internal/**} and nothing else.
 *
 * <p>A request is refused (403, empty body, no detail) when any user or Gateway identity header is present, when
 * the service headers are missing, repeated, or wrong. This closes header forgery and Gateway bypass: a request
 * that carries user or Gateway identity is never accepted as a service call, and a service call never becomes a
 * user. The filter is registered only inside the internal security chain.
 */
public final class BetaServiceAuthenticationFilter extends OncePerRequestFilter {

    static final String SERVICE_ID_HEADER = "X-Service-Id";
    static final String SERVICE_SECRET_HEADER = "X-Service-Secret";

    private static final List<String> USER_OR_GATEWAY_HEADERS = List.of(
            HttpHeaders.AUTHORIZATION,
            "X-Gateway-Secret",
            "X-User-Id",
            "X-Organization-Id",
            "X-Role",
            "X-Public-Id");

    private final BetaServiceCredentialVerifier verifier;

    public BetaServiceAuthenticationFilter(BetaServiceCredentialVerifier verifier) {
        this.verifier = verifier;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SecurityContextHolder.clearContext();
        if (!isValid(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        SecurityContextHolder.getContext().setAuthentication(verifier.authenticatedPrincipal());
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private boolean isValid(HttpServletRequest request) {
        for (String header : USER_OR_GATEWAY_HEADERS) {
            if (request.getHeader(header) != null) {
                return false;
            }
        }
        // Exactly one value per header. A repeated header is ambiguous and is refused.
        if (count(request, SERVICE_ID_HEADER) != 1 || count(request, SERVICE_SECRET_HEADER) != 1) {
            return false;
        }
        return verifier.matches(request.getHeader(SERVICE_ID_HEADER), request.getHeader(SERVICE_SECRET_HEADER));
    }

    private static int count(HttpServletRequest request, String header) {
        return Collections.list(request.getHeaders(header)).size();
    }
}
