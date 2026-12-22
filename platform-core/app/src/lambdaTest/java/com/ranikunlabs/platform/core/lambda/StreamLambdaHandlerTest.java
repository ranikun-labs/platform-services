package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the Lambda handler with an API Gateway proxy event. The handler boots the real Spring context with the
 * {@code lambda} profile (DynamoDB store, no DataSource). DynamoDB is never called: the endpoint override points
 * at a closed local port and the client is created lazily. No Docker is needed.
 */
class StreamLambdaHandlerTest {

    @BeforeAll
    static void lambdaEnvironment() {
        applyEnvironment();
    }

    /**
     * 모든 lambda 테스트 클래스가 공유하는 환경. 핸들러 컨텍스트는 JVM당 한 번만 뜨므로 어느 클래스가 먼저 돌아도
     * 같은 값이 있어야 한다. 값은 모두 테스트 자리값이며 비밀값이 아니다.
     */
    static void applyEnvironment() {
        // Same names as the Lambda environment variables.
        System.setProperty("PLATFORM_IDENTITY_ACCOUNT_STATUS_REGION", "ap-northeast-2");
        System.setProperty("PLATFORM_IDENTITY_ACCOUNT_STATUS_TABLE", "test-account-status");
        System.setProperty("PLATFORM_IDENTITY_HANDOFF_TABLE", "test-handoff");
        System.setProperty("PLATFORM_IDENTITY_ACCOUNT_STATUS_CLOCK_SKEW_SECONDS", "30");
        System.setProperty("PLATFORM_IDENTITY_ACCOUNT_STATUS_ENDPOINT_OVERRIDE", "http://127.0.0.1:9");
        ApiGatewayIpRateLimitTest.applyDevAiEnvironment();
    }

    @Test
    void bootsWithLambdaProfileAndRoutesApiGatewayProxyRequests() throws Exception {
        // Actuator health is served by Spring MVC on the single Lambda servlet context (no management port).
        // The status may be DOWN here (no real DynamoDB or readiness signal), so only the body shape is asserted.
        // show-details: never means the body has "status" but no components or details.
        String health = invoke("/actuator/health");
        assertThat(health).doesNotContain("\"statusCode\":404").contains("\\\"status\\\":")
                .doesNotContain("components").doesNotContain("details");
        // Metrics must not be reachable through API Gateway (prometheus scrape contract).
        assertThat(invoke("/actuator/prometheus")).contains("\"statusCode\":404");
        assertThat(invoke("/actuator/info")).contains("\"statusCode\":404");
        // An unknown path is a clean 404 from the dispatcher, not a crash.
        assertThat(invoke("/no-such-route")).contains("\"statusCode\":404");
    }

    private static String invoke(String path) throws Exception {
        String event = "{\"resource\":\"/{proxy+}\",\"path\":\"" + path + "\",\"httpMethod\":\"GET\","
                + "\"headers\":{\"Accept\":\"application/json\"},\"requestContext\":{\"identity\":{}},"
                + "\"body\":null,\"isBase64Encoded\":false}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new StreamLambdaHandler().handleRequest(
                new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)), out, context());
        return out.toString(StandardCharsets.UTF_8);
    }

    private static Context context() {
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAwsRequestId" -> "test-request";
                    case "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024;
                    default -> null;
                });
    }
}
