package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;

/**
 * Dev AI 비인증·남용 가능 경로의 IP 단위 제한(RPL-450). 경로별 버킷과 한도를 받아 한도를 넘으면 429와 Retry-After를 준다.
 *
 * <ul>
 *   <li>클라이언트 주소는 {@link HttpServletRequest#getRemoteAddr()}만 쓴다. 클라이언트가 보낸 X-Forwarded-For는 읽지 않는다.
 *       Lambda(API Gateway 이벤트)에서 이 값은 requestContext.identity.sourceIp다(aws-serverless-java-container-core
 *       AwsProxyHttpServletRequest#getRemoteAddr: ALB 출처일 때만 X-Forwarded-For를 본다). Spring의 forward-headers 설정은 없다.</li>
 *   <li>OPTIONS(CORS preflight)와 목록에 없는 경로는 세지 않는다.</li>
 *   <li>저장소 장애는 503으로 거부한다(fail-closed). 인증 정본이 같은 DynamoDB라 기존 동작과 맞춘다.</li>
 *   <li>응답 본문은 고정 오류 코드만 쓴다. 계정 존재 여부·IP·버킷 한도 값은 싣지 않는다.</li>
 *   <li>로그에는 버킷 이름과 예외 종류만 남기고 IP·이메일·토큰은 남기지 않는다.</li>
 * </ul>
 */
final class DevAiIpRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DevAiIpRateLimitFilter.class);
    static final String RATE_LIMITED_BODY = "{\"error\":\"RATE_LIMITED\"}";
    static final String UNAVAILABLE_BODY = "{\"error\":\"SERVICE_UNAVAILABLE\"}";

    /** 경로 하나의 버킷 설정. */
    record Bucket(String name, int limit, long windowSeconds) {
    }

    private final Map<String, Bucket> bucketsByPath;
    private final DevAiIpRateLimiter limiter;

    /**
     * @param bucketsByPath 제한할 경로(정확 일치)와 버킷. 여기 없는 경로는 세지 않는다.
     */
    DevAiIpRateLimitFilter(Map<String, Bucket> bucketsByPath, DevAiIpRateLimiter limiter) {
        this.bucketsByPath = Map.copyOf(Objects.requireNonNull(bucketsByPath));
        this.limiter = Objects.requireNonNull(limiter);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod()) || !bucketsByPath.containsKey(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Bucket bucket = bucketsByPath.get(request.getRequestURI());
        DevAiIpRateLimiter.Decision decision;
        try {
            decision = limiter.check(bucket.name(), request.getRemoteAddr(), bucket.limit(), bucket.windowSeconds());
        } catch (RuntimeException storageFailure) {
            log.warn("dev-ai ip rate limit unavailable: bucket={} cause={}", bucket.name(),
                    storageFailure.getClass().getSimpleName());
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, UNAVAILABLE_BODY);
            return;
        }
        if (!decision.allowed()) {
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            writeError(response, 429, RATE_LIMITED_BODY);
            return;
        }
        chain.doFilter(request, response);
    }

    private static void writeError(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.getWriter().write(body);
    }
}
