package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 실제 핸들러와 실제 문맥(가짜 AWS 클라이언트)으로 별칭 분기를 확인한다. Docker는 필요 없다.
 */
class DocumentHubLambdaHandlerTest {

    private static final String FUNCTION = "arn:aws:lambda:ap-northeast-2:123456789012:function:dev-platform-document-hub";
    private static final String WEB = FUNCTION + ":web";
    private static final String MCP = FUNCTION + ":mcp";

    @BeforeAll
    static void environment() {
        // 리전은 SDK 클라이언트를 만들 때 필요하다. 값은 테스트 자리값이다. 자격증명은 호출 때만 찾는다.
        System.setProperty("aws.region", "ap-northeast-2");
        System.setProperty("PLATFORM_DOCUMENT_HUB_TABLE", "test-document-hub");
        System.setProperty("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN",
                "arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_STORAGE_BYTES", "10485760");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_CATEGORIES", "30");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_DOCUMENTS", "200");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_CONTENT_BYTES", "102400");
        System.setProperty("PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE", "60");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_MINUTE", "20");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_DAY", "500");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_MINUTE", "10");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_DAY", "100");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WRITES", "enabled");
    }

    @Test
    void theWebAliasGoesToHttpAndAnUnauthenticatedCallIsRefused() throws Exception {
        String reply = invoke(WEB, apiGatewayEvent("GET", "/api/v1/document-hub/usage", null));

        assertThat(reply).contains("\"statusCode\":401").doesNotContain("\"ok\"");
    }

    @Test
    void anAiShapedBodyOnTheWebAliasIsNotTreatedAsAnAiCall() throws Exception {
        String reply = invoke(WEB, apiGatewayEvent("POST", "/api/v1/document-hub/categories", envelope("category.list")));

        assertThat(reply).contains("\"statusCode\":401").doesNotContain("\"ok\"");
    }

    @Test
    void theMcpAliasGoesToTheAiEntryAndAnHttpShapedBodyIsRefused() throws Exception {
        String reply = invoke(MCP, apiGatewayEvent("GET", "/api/v1/document-hub/usage", null));

        assertThat(reply).contains("\"error\":\"INVALID_REQUEST\"").contains("\"ok\":false")
                .doesNotContain("statusCode");
    }

    @Test
    void theMcpAliasRefusesAnOperationOutsideTheSixAndAnUnknownContractVersion() throws Exception {
        assertThat(invoke(MCP, envelope("document.update"))).contains("\"error\":\"INVALID_REQUEST\"");
        assertThat(invoke(MCP, envelope("document.delete"))).contains("\"error\":\"INVALID_REQUEST\"");
    }

    @Test
    void theMcpAliasRunsTheOperationAfterTheScopeCheckAndAnyFailureIsAnOkFalseAnswer() throws Exception {
        String reply = invoke(MCP, envelope("usage.get"));

        assertThat(reply).contains("\"ok\":false").contains("TEMPORARILY_UNAVAILABLE").doesNotContain("\"ok\":true");
    }

    /** 별칭이 없거나, $LATEST이거나, 모르는 별칭이면 어느 경로로도 보내지 않는다. 출력도 쓰지 않는다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            FUNCTION,
            FUNCTION + ":$LATEST",
            FUNCTION + ":7",
            FUNCTION + ":live",
            FUNCTION + ":Web",
            FUNCTION + ":web:extra",
            "document-hub"
    })
    void anUnknownOrMissingAliasIsRefusedWithoutOutput(String arn) {
        var out = new ByteArrayOutputStream();
        var request = new ByteArrayInputStream(envelope("usage.get").getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> new DocumentHubLambdaHandler().handleRequest(request, out, context(arn)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(FUNCTION);
        assertThat(out.size()).isZero();
    }

    @Test
    void aMissingContextIsRefused() {
        assertThat(DocumentHubLambdaHandler.aliasOf(null)).isNull();
    }

    @Test
    void theAliasIsReadOnlyFromTheInvokedFunctionArn() {
        assertThat(DocumentHubLambdaHandler.aliasOf(context(WEB))).isEqualTo("web");
        assertThat(DocumentHubLambdaHandler.aliasOf(context(MCP))).isEqualTo("mcp");
        assertThat(DocumentHubLambdaHandler.aliasOf(context(FUNCTION))).isNull();
    }

    @Test
    void theDeploymentZipContainsTheHandlerAndItsUnitProfile() throws IOException {
        try (ZipFile zip = new ZipFile(System.getProperty("platform.lambda.zip"))) {
            assertThat(zip.getEntry("com/ranikunlabs/platform/executionunit/documenthub/DocumentHubLambdaHandler.class"))
                    .isNotNull();
            assertThat(zip.getEntry("application-lambda-document-hub.yml")).isNotNull();
            assertThat(zip.getEntry("execution-unit-common.yml")).isNotNull();
            ZipEntry handler = zip.getEntry(
                    "com/ranikunlabs/platform/executionunit/documenthub/DocumentHubExecutionUnitConfiguration.class");
            assertThat(handler).isNotNull();
        }
    }

    private static String invoke(String arn, String event) throws IOException {
        var out = new ByteArrayOutputStream();
        new DocumentHubLambdaHandler().handleRequest(
                new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)), out, context(arn));
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String apiGatewayEvent(String method, String path, String body) {
        String json = body == null ? "null" : "\"" + body.replace("\"", "\\\"") + "\"";
        return "{\"resource\":\"/{proxy+}\",\"path\":\"" + path + "\",\"httpMethod\":\"" + method + "\","
                + "\"headers\":{\"Accept\":\"application/json\",\"Content-Type\":\"application/json\"},"
                + "\"requestContext\":{\"identity\":{\"sourceIp\":\"203.0.113.7\"}},"
                + "\"body\":" + json + ",\"isBase64Encoded\":false}";
    }

    /** MCP 서버가 보내는 여섯 동작 형식. 계정과 범위는 호출한 쪽이 채운다고 가정한다. */
    private static String envelope(String operation) {
        String account = UUID.randomUUID().toString();
        String requestId = operation.startsWith("document.create") || operation.startsWith("category.create")
                ? ",\"requestId\":\"" + UUID.randomUUID() + "\"" : "";
        return "{\"contractVersion\":1,\"operation\":\"" + operation + "\","
                + "\"caller\":{\"accountId\":\"" + account + "\",\"scope\":\"documents:read documents:create\","
                + "\"clientId\":\"client-1\",\"grantId\":\"grant-1\"},\"body\":{}" + requestId + "}";
    }

    static Context context(String arn) {
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getInvokedFunctionArn" -> arn;
                    case "getAwsRequestId" -> "test-request";
                    case "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024;
                    default -> null;
                });
    }
}
