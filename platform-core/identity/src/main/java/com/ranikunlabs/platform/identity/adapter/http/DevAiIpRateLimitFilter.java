package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Dev AI 비인증·남용 가능 경로의 IP 단위 제한(RPL-450). 경로별 버킷과 한도를 받아 한도를 넘으면 429와 Retry-After를 준다.
 *
 * <ul>
 *   <li>경로 판정은 디스패처가 쓰는 PathPattern 매칭을 파싱된 요청 경로에 적용한다(MAJOR-1). 핸들러에 실제 도달하는 요청을
 *       기준으로 버킷을 정한다. 원시 URI 문자열 비교는 %6Cogin 같은 인코딩 변형으로 우회되므로 쓰지 않는다.</li>
 *   <li>체인에 들어왔지만 버킷도 제외 목록도 아닌 변형(판정 불가)은 400 INVALID_REQUEST로 거부한다. 파싱이 실패해도 같다.</li>
 *   <li>클라이언트 주소는 {@link HttpServletRequest#getRemoteAddr()}만 쓴다. X-Forwarded-For는 읽지 않는다.
 *       Lambda(API Gateway 이벤트)에서 이 값은 requestContext.identity.sourceIp다(aws-serverless-java-container-core
 *       AwsProxyHttpServletRequest#getRemoteAddr: ALB 출처일 때만 X-Forwarded-For를 본다).</li>
 *   <li>주의: sourceIp는 API Gateway에 직접 붙은(DNS only) 요청일 때만 클라이언트 IP다. Cloudflare orange cloud 같은 앞단
 *       프록시를 거치면 sourceIp가 프록시 주소가 되어 모든 사용자가 한 버킷을 공유한다. 이 구현은 그 경우를 막지 못한다.</li>
 *   <li>OPTIONS(CORS preflight)는 세지 않는다. 제외 목록(logout, Google callback)은 세지 않고 통과시킨다.</li>
 *   <li>저장소 장애는 503으로 거부한다(fail-closed).</li>
 *   <li>응답 본문은 고정 오류 코드만 쓴다. 계정 존재 여부·IP·한도 값은 싣지 않는다. 로그에는 버킷 이름과 예외 종류만 남긴다.</li>
 * </ul>
 */
final class DevAiIpRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(DevAiIpRateLimitFilter.class);
    static final String RATE_LIMITED_BODY = "{\"error\":\"RATE_LIMITED\"}";
    static final String UNAVAILABLE_BODY = "{\"error\":\"SERVICE_UNAVAILABLE\"}";
    static final String INVALID_PATH_BODY = "{\"error\":\"INVALID_REQUEST\"}";

    /** 경로 하나의 버킷 설정. */
    record Bucket(String name, int limit, long windowSeconds) {
    }

    private static final PathPatternParser PATTERNS = PathPatternParser.defaultInstance;
    private final Map<PathPattern, Bucket> bucketsByPattern;
    private final Set<PathPattern> excludedPatterns;
    private final DevAiIpRateLimiter limiter;

    /**
     * @param bucketsByPath 제한할 리터럴 경로와 버킷
     * @param excluded      세지 않고 통과시킬 리터럴 경로(logout, Google callback). 체인 경로 중 여기도 버킷도 아닌 변형은 거부한다.
     */
    DevAiIpRateLimitFilter(Map<String, Bucket> bucketsByPath, Set<String> excluded, DevAiIpRateLimiter limiter) {
        Map<PathPattern, Bucket> compiled = new LinkedHashMap<>();
        Objects.requireNonNull(bucketsByPath).forEach((path, bucket) -> compiled.put(PATTERNS.parse(path), bucket));
        this.bucketsByPattern = Map.copyOf(compiled);
        this.excludedPatterns = Set.copyOf(excluded.stream().map(PATTERNS::parse).toList());
        this.limiter = Objects.requireNonNull(limiter);
    }

    DevAiIpRateLimitFilter(Map<String, Bucket> bucketsByPath, DevAiIpRateLimiter limiter) {
        this(bucketsByPath, Set.of(), limiter);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        try {
            return bucketFor(request) == null && isExcluded(request);
        } catch (RuntimeException unparseable) {
            // 파싱 실패는 doFilterInternal에서 400으로 거부한다.
            return false;
        }
    }

    /** 디스패처와 같은 방식으로 파싱한 경로로 버킷을 찾는다. 없으면 null. 파싱 실패는 예외가 그대로 나간다. */
    private Bucket bucketFor(HttpServletRequest request) {
        var path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
        for (Map.Entry<PathPattern, Bucket> entry : bucketsByPattern.entrySet()) {
            if (entry.getKey().matches(path)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private boolean isExcluded(HttpServletRequest request) {
        var path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
        return excludedPatterns.stream().anyMatch(pattern -> pattern.matches(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Bucket bucket;
        try {
            bucket = bucketFor(request);
            if (bucket == null && !isExcluded(request)) {
                // 체인에는 들어왔지만 어느 버킷에도 판정되지 않는 변형: 핸들러를 알 수 없으므로 거부한다.
                writeError(response, 400, INVALID_PATH_BODY);
                return;
            }
        } catch (RuntimeException unparseable) {
            writeError(response, 400, INVALID_PATH_BODY);
            return;
        }
        if (bucket == null) {
            chain.doFilter(request, response);
            return;
        }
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
