package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DevAiIpRateLimitFilterTest {

    private static final String LOGIN = DevAiAuthController.LOGIN;
    private static final DevAiIpRateLimitFilter.Bucket LOGIN_BUCKET = new DevAiIpRateLimitFilter.Bucket("login", 2, 60);

    /** 호출 인자를 기록하는 제한기. 결과는 고정 값을 돌려준다. */
    private static final class RecordingLimiter implements DevAiIpRateLimiter {
        final List<String> addresses = new ArrayList<>();
        DevAiIpRateLimiter.Decision next = Decision.ALLOWED;
        RuntimeException failure;

        @Override
        public Decision check(String bucket, String clientAddress, int limit, long windowSeconds) {
            addresses.add(clientAddress);
            if (failure != null) {
                throw failure;
            }
            return next;
        }
    }

    private static MockHttpServletRequest post(String uri, String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    @Test
    void rejectedRequestGets429WithRetryAfterAndFixedBodyAndDoesNotReachController() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        limiter.next = new DevAiIpRateLimiter.Decision(false, 42);
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), limiter);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(LOGIN, "203.0.113.7"), response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("42");
        assertThat(response.getContentAsString()).isEqualTo(DevAiIpRateLimitFilter.RATE_LIMITED_BODY);
        assertThat(response.getContentAsString()).doesNotContain("203.0.113.7", "login", "exists");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void allowedRequestPassesThrough() throws Exception {
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), new RecordingLimiter());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(LOGIN, "203.0.113.7"), response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void forgedForwardedForHeaderIsIgnored() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), limiter);
        MockHttpServletRequest request = post(LOGIN, "203.0.113.7");
        request.addHeader("X-Forwarded-For", "198.51.100.99");
        request.addHeader("X-Real-IP", "198.51.100.98");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertThat(limiter.addresses).containsExactly("203.0.113.7");
    }

    @Test
    void storageFailureFailsClosedWith503() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        limiter.failure = new IllegalStateException("dynamo timeout");
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), limiter);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(LOGIN, "203.0.113.7"), response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).isEqualTo(DevAiIpRateLimitFilter.UNAVAILABLE_BODY);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void optionsPreflightAndUnlistedPathsAreNotCounted() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), limiter);

        MockHttpServletRequest preflight = new MockHttpServletRequest("OPTIONS", LOGIN);
        preflight.setRemoteAddr("203.0.113.7");
        filter.doFilter(preflight, new MockHttpServletResponse(), new MockFilterChain());
        DevAiIpRateLimitFilter withExclusion = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET),
                Set.of(DevAiAuthController.LOGOUT), limiter);
        MockFilterChain logoutChain = new MockFilterChain();
        withExclusion.doFilter(post(DevAiAuthController.LOGOUT, "203.0.113.7"), new MockHttpServletResponse(), logoutChain);

        assertThat(limiter.addresses).isEmpty();
        assertThat(logoutChain.getRequest()).isNotNull();
    }

    /** MAJOR-1 회귀: 인코딩 변형도 디스패처와 같은 경로로 판정해 한도를 건너뛸 수 없다. */
    @Test
    void percentEncodedVariantsOfLimitedPathsAreStillRateLimited() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        limiter.next = new DevAiIpRateLimiter.Decision(false, 9);
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), limiter);
        for (String uri : List.of("/api/v1/auth/dev-ai/session/%6Cogin", "/api/v1/auth/dev-ai/session/login")) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(post(uri, "203.0.113.7"), response, chain);
            assertThat(response.getStatus()).as(uri).isEqualTo(429);
            assertThat(chain.getRequest()).as(uri).isNull();
        }
        assertThat(limiter.addresses).hasSize(2);
    }

    /** 체인에 들어왔지만 버킷도 제외도 아닌 판정 불가 변형은 핸들러에 닿기 전에 거부한다. */
    @Test
    void undeterminableChainVariantIsRejectedBeforeTheHandler() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET),
                Set.of(DevAiAuthController.LOGOUT), limiter);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post("/api/v1/auth/dev-ai/session/logIn", "203.0.113.7"), response, chain);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).isEqualTo(DevAiIpRateLimitFilter.INVALID_PATH_BODY);
        assertThat(chain.getRequest()).isNull();
        assertThat(limiter.addresses).isEmpty();
    }

    /** RPL-450: Lambda에서 루프백·주소 없음이면 계수하지 않고 503으로 거부한다(저장소 장애와 같은 응답 형식). */
    @Test
    void requireClientIpRejectsLoopbackOrMissingAddressWith503WithoutCounting() throws Exception {
        for (String address : new String[] {"127.0.0.1", "127.0.0.2", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1",
                "0.0.0.0", "::", "", "   ", "not-an-ip", "example.com", "999.1.1.1", "203.0.113.7%eth0", null}) {
            RecordingLimiter limiter = new RecordingLimiter();
            DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), Set.of(),
                    limiter, true);
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(post(LOGIN, address), response, chain);

            assertThat(response.getStatus()).as(address).isEqualTo(503);
            assertThat(response.getContentAsString()).as(address).isEqualTo(DevAiIpRateLimitFilter.UNAVAILABLE_BODY);
            assertThat(response.getHeader("Retry-After")).as(address).isNull();
            assertThat(chain.getRequest()).as(address).isNull();
            assertThat(limiter.addresses).as(address).isEmpty();
        }
    }

    @Test
    void requireClientIpStillCountsRealClientAddresses() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), Set.of(), limiter, true);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(LOGIN, "203.0.113.7"), new MockHttpServletResponse(), chain);
        filter.doFilter(post(LOGIN, "2001:db8::42"), new MockHttpServletResponse(), new MockFilterChain());

        assertThat(limiter.addresses).containsExactly("203.0.113.7", "2001:db8::42");
        assertThat(chain.getRequest()).isNotNull();
    }

    /** 인터넷에서 온 요청의 주소일 수 없는 대역은 세지 않고 503이다. 대역 바로 밖의 공개 주소는 그대로 센다. */
    @Test
    void requireClientIpRejectsNonPublicRangesAndKeepsTheirPublicNeighbours() throws Exception {
        List<String> refused = List.of("10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255", "192.168.0.0", "192.168.255.255",
                "100.64.0.0", "100.127.255.255", "169.254.0.0", "169.254.255.255", "::ffff:10.0.0.5", "::ffff:100.64.0.5",
                "fc00::", "fd00::5", "fdff:ffff::1", "fe80::", "febf::1");
        List<String> counted = List.of("9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0",
                "100.63.255.255", "100.128.0.0", "169.253.255.255", "169.255.0.0", "::ffff:203.0.113.7",
                "2001:db8::1", "2606:4700::1111", "2a00:1450::1");
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), Set.of(), limiter, true);
        for (String address : refused) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(post(LOGIN, address), response, chain);
            assertThat(response.getStatus()).as(address).isEqualTo(503);
            assertThat(response.getContentAsString()).as(address).isEqualTo(DevAiIpRateLimitFilter.UNAVAILABLE_BODY);
            assertThat(chain.getRequest()).as(address).isNull();
        }
        assertThat(limiter.addresses).isEmpty();
        for (String address : counted) {
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(post(LOGIN, address), new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(address).isNotNull();
        }
        assertThat(limiter.addresses).isEqualTo(counted);
    }

    /** 플래그가 꺼진 로컬·ECS 경로는 기존 동작을 그대로 쓴다(루프백도 계수한다). */
    @Test
    void flagOffKeepsExistingBehaviourForLoopbackAddress() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET), Set.of(), limiter, false);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(LOGIN, "127.0.0.1"), new MockHttpServletResponse(), chain);

        assertThat(limiter.addresses).containsExactly("127.0.0.1");
        assertThat(chain.getRequest()).isNotNull();
    }

    /** 제외 경로(logout)는 버킷이 없으므로 플래그와 무관하게 세지 않고 통과한다. */
    @Test
    void requireClientIpDoesNotAffectExcludedPaths() throws Exception {
        RecordingLimiter limiter = new RecordingLimiter();
        DevAiIpRateLimitFilter filter = new DevAiIpRateLimitFilter(Map.of(LOGIN, LOGIN_BUCKET),
                Set.of(DevAiAuthController.LOGOUT), limiter, true);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(post(DevAiAuthController.LOGOUT, "127.0.0.1"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(limiter.addresses).isEmpty();
    }
}
