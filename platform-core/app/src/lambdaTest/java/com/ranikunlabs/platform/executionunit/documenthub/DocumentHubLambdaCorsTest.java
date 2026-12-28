package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;

import com.amazonaws.services.lambda.runtime.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.mockito.Mockito;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 배포 모양(payload 1.0, Host 머리말, headers와 multiValueHeaders 둘 다, requestContext)의 이벤트로
 * 허용 출처의 CORS 머리말이 나가는지, 다른 출처에는 나가지 않는지 확인한다. 검색어의 퍼센트 부호도 정상 요청으로 받는다.
 */
class DocumentHubLambdaCorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ALLOWED = DocumentHubLambdaTestEnvironment.ALLOWED_ORIGIN;
    private static final String OTHER = "https://evil.example";
    private static final String API_HOST = "api.devai.ranikunlabs.com";
    private static final String BASE = "/api/v1/document-hub";
    private static final String DOCUMENT = BASE + "/documents/3f2c6b1e-6a5b-4a57-9d0e-8a1f2b3c4d5e";

    @BeforeAll
    static void environment() throws ClassNotFoundException {
        DocumentHubLambdaTestEnvironment.prepare();
    }

    /** 다른 시험 클래스가 남긴 실패 스텁을 덮어쓴다. 이 클래스의 응답은 성공 경로로 고정한다. */
    @BeforeEach
    void succeedingStubs() {
        doReturn(InvokeResponse.builder().statusCode(200).payload(SdkBytes.fromUtf8String(
                "{\"accountId\":\"" + UUID.randomUUID() + "\"}")).build())
                .when(DocumentHubLambdaTestStubConfiguration.IDENTITY).invoke(any(InvokeRequest.class));
        doReturn(UpdateItemResponse.builder().build())
                .when(DocumentHubLambdaTestStubConfiguration.DYNAMO).updateItem(any(UpdateItemRequest.class));
        doReturn(GetItemResponse.builder().build())
                .when(DocumentHubLambdaTestStubConfiguration.DYNAMO).getItem(any(GetItemRequest.class));
        doReturn(QueryResponse.builder().items(List.of()).lastEvaluatedKey(Map.of()).build())
                .when(DocumentHubLambdaTestStubConfiguration.DYNAMO).query(any(QueryRequest.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"100%", "50% 할인", "a+b", "%25", "한글 검색"})
    void aSearchWithAPercentSignOrOtherTextIsAnsweredNormally(String query) throws Exception {
        Map<String, Object> event = event("GET", BASE + "/documents", ALLOWED, null,
                Map.of("q", query));

        JsonNode reply = answer(event);

        assertThat(reply.path("statusCode").asInt()).isEqualTo(200);
    }

    @Test
    void anActualRequestFromTheAllowedOriginGetsTheCorsHeaderForEveryMethod() throws Exception {
        for (String method : List.of("GET", "POST", "PATCH", "DELETE")) {
            String path = method.equals("GET") || method.equals("POST") ? BASE + "/documents" : DOCUMENT;
            String body = method.equals("POST") ? "{}" : method.equals("PATCH") ? "{\"title\":\"a\",\"expectedVersion\":1}" : null;

            JsonNode reply = answer(event(method, path, ALLOWED, body, null));

            assertThat(allowOrigin(reply)).as("actual " + method).isEqualTo(ALLOWED);
            assertThat(responseHeader(reply, "Access-Control-Expose-Headers"))
                    .as("exposed headers " + method).contains("Retry-After").contains("Content-Disposition");
        }
    }

    @Test
    void aPreflightFromTheAllowedOriginGetsTheCorsHeaderForEveryMethod() throws Exception {
        for (String method : List.of("GET", "POST", "PATCH", "DELETE")) {
            String path = method.equals("GET") || method.equals("POST") ? BASE + "/documents" : DOCUMENT;
            Map<String, Object> event = event("OPTIONS", path, ALLOWED, null, null);
            addPreflightHeaders(event, method);

            JsonNode reply = answer(event);

            assertThat(allowOrigin(reply)).as("preflight " + method + " reply " + reply).isEqualTo(ALLOWED);
        }
    }

    @Test
    void anotherOriginGetsNoCorsHeaderForAnActualRequestOrAPreflight() throws Exception {
        assertThat(allowOrigin(answer(event("GET", BASE + "/documents", OTHER, null, null)))).isNull();

        Map<String, Object> preflight = event("OPTIONS", BASE + "/documents", OTHER, null, null);
        addPreflightHeaders(preflight, "GET");
        assertThat(allowOrigin(answer(preflight))).isNull();
    }

    /** 사전 요청 머리말을 headers와 multiValueHeaders 둘 다에 넣는다. 한쪽만 넣으면 컨테이너가 다른 쪽을 읽어 시험이 빗나간다. */
    @SuppressWarnings("unchecked")
    private static void addPreflightHeaders(Map<String, Object> event, String method) {
        String requested = "authorization,content-type,idempotency-key";
        ((Map<String, String>) event.get("headers")).put("Access-Control-Request-Method", method);
        ((Map<String, String>) event.get("headers")).put("Access-Control-Request-Headers", requested);
        Map<String, List<String>> multi = (Map<String, List<String>>) event.get("multiValueHeaders");
        multi.put("Access-Control-Request-Method", List.of(method));
        multi.put("Access-Control-Request-Headers", List.of(requested));
    }

    /** 다른 시험 클래스가 같은 가짜 클라이언트를 쓴다. 이 클래스가 남긴 성공 스텁을 지운다. */
    @AfterEach
    void resetSharedMocks() {
        Mockito.reset(DocumentHubLambdaTestStubConfiguration.DYNAMO, DocumentHubLambdaTestStubConfiguration.IDENTITY);
    }

    /** 응답의 허용 출처 머리말. 단일 값과 여러 값 형식 둘 다 보고, 이름은 대소문자와 무관하게 찾는다. */
    private static String allowOrigin(JsonNode reply) {
        return responseHeader(reply, "Access-Control-Allow-Origin");
    }

    private static String responseHeader(JsonNode reply, String name) {
        for (String section : List.of("headers", "multiValueHeaders")) {
            for (Map.Entry<String, JsonNode> header : reply.path(section).properties()) {
                if (header.getKey().equalsIgnoreCase(name)) {
                    JsonNode value = header.getValue();
                    return value.isArray() ? value.get(0).asString() : value.asString();
                }
            }
        }
        return null;
    }

    private static JsonNode answer(Map<String, Object> event) throws Exception {
        var out = new ByteArrayOutputStream();
        new DocumentHubLambdaHandler().handleRequest(
                new ByteArrayInputStream(JSON.writeValueAsBytes(event)), out, context());
        return JSON.readTree(out.toString(StandardCharsets.UTF_8));
    }

    private static Context context() {
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getInvokedFunctionArn" -> DocumentHubLambdaTestEnvironment.FUNCTION + ":web";
                    case "getAwsRequestId" -> "cors-test";
                    case "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024;
                    default -> null;
                });
    }

    /** 배포 모양의 payload 1.0 이벤트. headers와 multiValueHeaders를 둘 다 채운다. */
    private static Map<String, Object> event(String method, String path, String origin, String body,
                                             Map<String, String> query) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Host", API_HOST);
        headers.put("X-Forwarded-Proto", "https");
        headers.put("X-Forwarded-For", "203.0.113.9");
        headers.put("Authorization", "Bearer test-token");
        headers.put("Content-Type", "application/json");
        headers.put("Idempotency-Key", "cors-key");
        if (origin != null) {
            headers.put("Origin", origin);
        }
        Map<String, List<String>> multi = new LinkedHashMap<>();
        headers.forEach((name, value) -> multi.put(name, List.of(value)));
        Map<String, List<String>> multiQuery = query == null ? null : new LinkedHashMap<>();
        if (query != null) {
            for (Map.Entry<String, String> entry : query.entrySet()) {
                multiQuery.put(entry.getKey(), List.of(entry.getValue()));
            }
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("version", "1.0");
        event.put("resource", path);
        event.put("path", path);
        event.put("httpMethod", method);
        event.put("headers", headers);
        event.put("multiValueHeaders", multi);
        event.put("queryStringParameters", query);
        event.put("multiValueQueryStringParameters", multiQuery);
        event.put("requestContext", Map.of(
                "domainName", API_HOST,
                "httpMethod", method,
                "path", path,
                "protocol", "HTTP/1.1",
                "requestId", UUID.randomUUID().toString(),
                "stage", "$default",
                "identity", Map.of("sourceIp", "203.0.113.9", "userAgent", "test-agent")));
        event.put("pathParameters", null);
        event.put("stageVariables", null);
        event.put("body", body);
        event.put("isBase64Encoded", false);
        return event;
    }
}
