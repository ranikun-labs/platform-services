package com.ranikunlabs.platform.core.lambda;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 주소 관련 헤더를 요청마다 바꿔도 주소별 제한을 피하지 못하는지 실제 Lambda 핸들러로 확인한다(RPL-450).
 * DynamoDB는 {@link LambdaRateLimitProbe} 대역이다. 네트워크를 쓰지 않는다.
 */
class ForgedClientAddressBypassTest {

    private static final String BASE = "/api/v1/auth/dev-ai/";
    private static final String[] ADDRESS_HEADERS = {
            "X-Forwarded-For", "x-forwarded-for", "Forwarded", "X-Real-IP", "CF-Connecting-IP", "True-Client-IP",
            "X-Client-IP", "X-Cluster-Client-IP", "X-Original-Forwarded-For", "X-Amzn-Source-Ip", "sourceIp"};

    /** 경로별 한도. login은 시험 설정 3, 나머지는 코드 기본값이다. */
    private static final Map<String, Integer> LIMITS = Map.ofEntries(
            Map.entry("session/login", 3), Map.entry("signup", 30), Map.entry("email-verification/request", 30),
            Map.entry("email-verification/confirm", 20), Map.entry("session/refresh", 60),
            Map.entry("password-reset/request", 5), Map.entry("password-reset/confirm", 20),
            Map.entry("google/start", 20), Map.entry("google/signup", 20), Map.entry("google/signup/confirm", 20),
            Map.entry("google/signup/disconnect-access", 20),
            Map.entry("consent/token", 30), Map.entry("consent/confirm", 30),
            Map.entry("consent/email-code/request", 30), Map.entry("consent/email-code/confirm", 30));

    @BeforeAll
    static void setUp() {
        StreamLambdaHandlerTest.applyEnvironment();
    }

    @BeforeEach
    void reset() {
        LambdaRateLimitProbe.reset();
    }

    private static int post(String path, String sourceIp, String forged) throws Exception {
        Map<String, String> headers = ApiGatewayIpRateLimitTest.jsonHeaders();
        if (forged != null) {
            for (String name : ADDRESS_HEADERS) {
                headers.put(name, name.equals("Forwarded") ? "for=" + forged + ";proto=https" : forged);
            }
        }
        return ApiGatewayIpRateLimitTest.invoke(ApiGatewayIpRateLimitTest.event(
                BASE + path, ApiGatewayIpRateLimitTest.identity(sourceIp), headers)).status();
    }

    @Test
    void rotatingForgedHeadersStillHitsTheLimitOnEveryBucket() throws Exception {
        for (Map.Entry<String, Integer> e : LIMITS.entrySet()) {
            LambdaRateLimitProbe.reset();
            int limited = 0;
            // 고정 창 경계를 한 번 지나더라도 판정할 수 있게 한도의 두 배보다 한 번 더 보낸다.
            int sent = e.getValue() * 2 + 1;
            for (int i = 0; i < sent; i++) {
                if (post(e.getKey(), "203.0.113.7", "198.51.100." + (i + 1)) == 429) {
                    limited++;
                }
            }
            List<String> keys = LambdaRateLimitProbe.attemptedKeys().stream()
                    .map(k -> k.substring(0, k.lastIndexOf('#'))).distinct().toList();
            assertThat(keys).as(e.getKey()).hasSize(1);
            assertThat(limited).as(e.getKey()).isPositive();
            assertThat(sent - limited).as(e.getKey()).isBetween(e.getValue(), e.getValue() * 2);
        }
    }

    @Test
    void forgedHeaderCannotReplaceAMissingOrLoopbackAddress() throws Exception {
        for (String address : new String[] {null, "", "127.0.0.1", "::1", "0.0.0.0", "unknown"}) {
            assertThat(post("session/login", address, "198.51.100.9")).as("source=" + address).isEqualTo(503);
        }
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();
    }

    @Test
    void ipv6AddressesInTheSame64ShareOneCounter() throws Exception {
        post("session/login", "2001:db8:1:2::1", null);
        post("session/login", "2001:db8:1:2:ffff:ffff:ffff:ffff", null);
        post("session/login", "2001:db8:1:3::1", null);
        post("session/login", "::ffff:203.0.113.7", null);
        post("session/login", "203.0.113.7", null);
        List<String> ids = LambdaRateLimitProbe.attemptedKeys().stream().map(k -> k.substring(0, k.lastIndexOf('#'))).toList();
        assertThat(ids).hasSize(5);
        assertThat(ids.get(1)).isEqualTo(ids.get(0));
        assertThat(ids.get(2)).isNotEqualTo(ids.get(0));
        assertThat(ids.get(4)).isEqualTo(ids.get(3));
    }

    /** 인터넷에서 온 요청의 주소일 수 없는 대역이면 위조 헤더가 있어도 세지 않고 503으로 거부한다. */
    @Test
    void nonPublicSourceAddressIsRefusedOnEveryPathWithoutCounting() throws Exception {
        for (String path : LIMITS.keySet()) {
            for (String address : new String[] {"10.0.0.5", "172.16.0.5", "192.168.0.5", "100.64.0.5", "169.254.1.1", "fd00::5", "fe80::5"}) {
                assertThat(post(path, address, "198.51.100.9")).as(path + " source=" + address).isEqualTo(503);
            }
        }
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();
    }
}
