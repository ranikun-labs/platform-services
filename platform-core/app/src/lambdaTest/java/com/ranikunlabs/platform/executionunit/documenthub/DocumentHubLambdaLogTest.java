package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.lambda.runtime.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

/**
 * 실제 핸들러로 요청을 보내고, 검색어·토큰·본문 표식이 로그에 남지 않는지 확인한다. 실패는 저장소가 일으키도록 만든다.
 */
class DocumentHubLambdaLogTest {

    /** 표식은 실제 값이 아니다. 로그에 나오면 이 문자열이 그대로 보인다. */
    private static final String QUERY = "SENTINEL-QUERY-91c2";
    /** 따옴표 없는 표식. 파서 오류 메시지에 그대로 되살아나는지 본다. */
    private static final String UNQUOTED_BODY = "SENTINELBODY20AA";
    private static final String TOKEN = "SENTINEL-TOKEN-5e07";
    private static final String BODY = "SENTINEL-BODY-20aa";
    private static final String ORIGIN = "https://hub.example.test";
    private static final String CLIENT_IP = "203.0.113.9";
    private static final String AGENT = "SENTINEL-AGENT-7d31 Mozilla/5.0";
    private static final String FUNCTION = "arn:aws:lambda:ap-northeast-2:123456789012:function:dev-platform-document-hub";

    private ListAppender<ILoggingEvent> logs;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private java.io.PrintStream originalOut;
    private java.io.PrintStream originalErr;

    @BeforeAll
    static void environment() throws ClassNotFoundException {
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
        System.setProperty("PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS", ORIGIN);
        // 핸들러 첫 초기화(Spring 문맥 시작) 때 Boot가 로그 설정을 다시 잡아, 시험 중에 붙인 수집기가 떨어진다.
        // 수집기를 붙이기 전에 미리 초기화해 두어야 로그 시험이 실제로 로그를 본다.
        Class.forName("com.ranikunlabs.platform.executionunit.documenthub.DocumentHubLambdaHandler");
    }

    @BeforeEach
    void captureLogs() {
        // 저장소가 표식을 담은 예외를 던지게 한다. 로그에 예외 메시지가 옮겨 가는지도 함께 본다.
        RuntimeException failure = new IllegalStateException("store failed " + QUERY + " " + BODY);
        when(DocumentHubLambdaTestStubConfiguration.DYNAMO.query(any(QueryRequest.class))).thenThrow(failure);
        when(DocumentHubLambdaTestStubConfiguration.DYNAMO.scan(any(ScanRequest.class))).thenThrow(failure);
        when(DocumentHubLambdaTestStubConfiguration.DYNAMO.getItem(any(GetItemRequest.class))).thenThrow(failure);
        when(DocumentHubLambdaTestStubConfiguration.DYNAMO.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(failure);
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new java.io.PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new java.io.PrintStream(stderr, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void releaseLogs() {
        System.setOut(originalOut);
        System.setErr(originalErr);
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    @Test
    void aMcpSearchFailureLogsNoQueryOrBodyMarkerAndNoAccountOrProcessText() throws Exception {
        String reply = invoke(FUNCTION + ":mcp", envelope("document.search", "{\"q\":\"" + QUERY + "\"}", null));

        assertThat(reply).contains("TEMPORARILY_UNAVAILABLE").doesNotContain(QUERY);
        assertNoMarkers(QUERY, BODY, TOKEN);
    }

    @Test
    void aMcpCreateFailureLogsNoBodyMarker() throws Exception {
        String body = "{\"title\":\"" + BODY + "\",\"categoryId\":\"" + UUID.randomUUID() + "\",\"content\":\"" + BODY + "\"}";
        String reply = invoke(FUNCTION + ":mcp", envelope("document.create", body, UUID.randomUUID().toString()));

        assertThat(reply).contains("\"ok\":false").doesNotContain(BODY);
        assertNoMarkers(BODY, QUERY, TOKEN);
    }

    @Test
    void aWebRequestWithATokenLogsNoTokenOrQueryMarker() throws Exception {
        // Identity 응답이 예외로 끝나도 토큰은 로그에 나가지 않는다.
        when(DocumentHubLambdaTestStubConfiguration.IDENTITY.invoke(any(software.amazon.awssdk.services.lambda.model.InvokeRequest.class)))
                .thenThrow(new IllegalStateException("identity " + TOKEN));
        String event = "{\"resource\":\"/{proxy+}\",\"path\":\"/api/v1/document-hub/documents\",\"httpMethod\":\"GET\","
                + "\"headers\":{\"Accept\":\"application/json\",\"Authorization\":\"Bearer " + TOKEN + "\"},"
                + "\"multiValueHeaders\":{\"Authorization\":[\"Bearer " + TOKEN + "\"]},"
                + "\"multiValueQueryStringParameters\":{\"q\":[\"" + QUERY + "\"]},"
                + "\"queryStringParameters\":{\"q\":\"" + QUERY + "\"},"
                + "\"requestContext\":{\"identity\":{\"sourceIp\":\"203.0.113.7\"}},\"body\":null,\"isBase64Encoded\":false}";

        String reply = invoke(FUNCTION + ":web", event);

        assertThat(reply).contains("\"statusCode\":503").doesNotContain(TOKEN).doesNotContain(QUERY);
        assertNoMarkers(TOKEN, QUERY);
    }

    @Test
    void aWebRequestLogsNoDocumentIdClientIpOrBrowserText() throws Exception {
        String documentId = UUID.randomUUID().toString();
        String event = "{\"resource\":\"/{proxy+}\",\"path\":\"/api/v1/document-hub/documents/" + documentId + "\","
                + "\"httpMethod\":\"GET\",\"headers\":{\"Accept\":\"application/json\",\"User-Agent\":\"" + AGENT + "\"},"
                + "\"multiValueHeaders\":{\"User-Agent\":[\"" + AGENT + "\"]},"
                + "\"requestContext\":{\"identity\":{\"sourceIp\":\"" + CLIENT_IP + "\",\"userAgent\":\"" + AGENT + "\"}},"
                + "\"body\":null,\"isBase64Encoded\":false}";

        String reply = invoke(FUNCTION + ":web", event);

        assertThat(reply).contains("\"statusCode\"");
        List<String> lines = formattedLogLines();
        assertThat(lines).as("logged lines").noneMatch(line -> line.contains(documentId)
                || line.contains(CLIENT_IP) || line.contains(AGENT));
        assertThat(lines).as("operational access line")
                .anyMatch(line -> line.matches(
                        "access method=GET path=/api/v1/document-hub/documents/\\{documentId} status=401 elapsedMs=\\d+"));
    }

    @Test
    void aMalformedWebEventLogsNoBodyOrQueryMarker() throws Exception {
        // 잘못된 이벤트 JSON의 토큰이 파서 오류 메시지에 되살아나는지 본다.
        String event = "{\"resource\":\"/{proxy+}\",\"path\":\"/api/v1/document-hub/documents\",\"httpMethod\":\"POST\","
                + "\"headers\":{\"Accept\":\"application/json\"},\"body\":" + UNQUOTED_BODY + ",\"isBase64Encoded\":false,\"q\":\"" + QUERY + "\"}";

        try {
            invoke(FUNCTION + ":web", event);
        } catch (RuntimeException expected) {
            // 응답 방식은 상관없다. 로그만 본다.
        }

        assertNoMarkers(UNQUOTED_BODY, QUERY);
    }

    @Test
    void aBrokenPercentEscapeBeforeTheIdAnswersInvalidRequestAndLogsNoPath() throws Exception {
        String reply = invoke(FUNCTION + ":web", webGet("/api/v1/document-hub/documents/%zzPREMARK"));

        assertNoMarkers("PREMARK");
        assertThat(reply).doesNotContain("PREMARK").contains("\"statusCode\":400").contains("INVALID_REQUEST");
    }

    @Test
    void aBrokenPercentEscapeAfterTheIdAnswersInvalidRequestAndLogsNoPath() throws Exception {
        String reply = invoke(FUNCTION + ":web", webGet("/api/v1/document-hub/documents/12345678-%zzPOSTMARK"));

        assertNoMarkers("POSTMARK");
        assertThat(reply).doesNotContain("POSTMARK").contains("\"statusCode\":400").contains("INVALID_REQUEST");
    }

    @Test
    void aDotDotPathAnswersInvalidRequestAndLogsNoPath() throws Exception {
        String reply = invoke(FUNCTION + ":web", webGet("/api/v1/document-hub/documents/../DOTMARK"));

        assertThat(reply).doesNotContain("DOTMARK");
        assertNoMarkers("DOTMARK");
    }

    @Test
    void aBrokenEscapeRefusalKeepsTheCorsHeaderForAnAllowedOrigin() throws Exception {
        String event = webGet("/api/v1/document-hub/documents/%zzORIGINMARK").replace("\"headers\":{",
                "\"headers\":{\"Origin\":\"" + ORIGIN + "\",");

        String reply = invoke(FUNCTION + ":web", event);

        assertNoMarkers("ORIGINMARK");
        assertThat(reply).contains("\"statusCode\":400").contains("INVALID_REQUEST").contains("Access-Control-Allow-Origin");
    }

    private static String webGet(String path) {
        return "{\"resource\":\"/{proxy+}\",\"path\":\"" + path + "\",\"httpMethod\":\"GET\","
                + "\"headers\":{\"Accept\":\"application/json\"},"
                + "\"requestContext\":{\"identity\":{\"sourceIp\":\"" + CLIENT_IP + "\"}},"
                + "\"body\":null,\"isBase64Encoded\":false}";
    }

    private List<String> formattedLogLines() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    /** 모든 로그 문장과 예외 메시지를 모아 표식이 없는지 본다. */
    private void assertNoMarkers(String... markers) {
        List<String> seen = logs.list.stream().map(event -> {
            StringBuilder text = new StringBuilder(event.getFormattedMessage());
            if (event.getThrowableProxy() != null) {
                text.append(' ').append(event.getThrowableProxy().getMessage());
            }
            return text.toString();
        }).toList();
        for (String marker : markers) {
            assertThat(seen).as("log text containing a marker").noneMatch(text -> text.contains(marker));
            assertThat(stdout.toString(StandardCharsets.UTF_8)).as("stdout").doesNotContain(marker);
            assertThat(stderr.toString(StandardCharsets.UTF_8)).as("stderr").doesNotContain(marker);
        }
    }

    private static String invoke(String arn, String event) throws Exception {
        var out = new ByteArrayOutputStream();
        new DocumentHubLambdaHandler().handleRequest(
                new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)), out, context(arn));
        return out.toString(StandardCharsets.UTF_8);
    }

    /** MCP 서버가 보내는 형식. 계정은 호출한 쪽이 채운다. requestId는 생성 동작에만 쓴다. */
    private static String envelope(String operation, String body, String requestId) {
        String request = requestId == null ? "" : ",\"requestId\":\"" + requestId + "\"";
        return "{\"contractVersion\":1,\"operation\":\"" + operation + "\","
                + "\"caller\":{\"accountId\":\"" + UUID.randomUUID() + "\",\"scope\":\"documents:read documents:create\","
                + "\"clientId\":\"client-1\",\"grantId\":\"grant-1\"},\"body\":" + body + request + "}";
    }

    private static Context context(String arn) {
        return (Context) java.lang.reflect.Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getInvokedFunctionArn" -> arn;
                    case "getAwsRequestId" -> "test-request";
                    case "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024;
                    default -> null;
                });
    }
}
