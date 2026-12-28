package com.ranikunlabs.platform.executionunit.documenthub;

import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.LogFormatter;
import com.amazonaws.serverless.proxy.internal.servlet.AwsHttpServletResponse;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.ranikunlabs.platform.documenthub.adapter.ai.DocumentHubAiEntry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.SecurityContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 문서 허브 Lambda 진입점. 핸들러 이름은 {@code com.ranikunlabs.platform.executionunit.documenthub.DocumentHubLambdaHandler::handleRequest}.
 *
 * <p>호출된 함수 ARN의 별칭으로만 경로를 나눈다. 요청 내용으로는 나누지 않는다.
 * <ul>
 *   <li>{@code web}: API Gateway 요청을 HTTP 처리로 보낸다.</li>
 *   <li>{@code mcp}: MCP 서버의 요청을 AI 진입({@link DocumentHubAiEntry})으로 보낸다.</li>
 *   <li>별칭이 없거나, {@code $LATEST}이거나, 모르는 별칭이면 어느 경로로도 보내지 않고 거부한다.</li>
 * </ul>
 * 거부는 예외로 끝낸다. 호출한 쪽은 함수 오류로 받는다. 예외 메시지에는 ARN을 넣지 않는다.
 *
 * <p>SnapStart: 문맥은 초기화 때 한 번 만든다. 계정 확인 클라이언트와 DynamoDB 클라이언트는 처음 쓸 때 연결한다.
 * 프로필은 {@code lambda-document-hub}로 고정한다. 다른 실행 단위 프로필이 함께 켜지면 기동이 멈춘다.
 */
public class DocumentHubLambdaHandler implements RequestStreamHandler {

    static final String PROFILE = DocumentHubExecutionUnitConfiguration.PROFILE;
    static final String WEB_ALIAS = "web";
    static final String MCP_ALIAS = "mcp";

    private static final Logger LOG = LoggerFactory.getLogger(DocumentHubLambdaHandler.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String INVALID_REQUEST_BODY = "{\"error\":\"INVALID_REQUEST\"}";
    private static final ThreadLocal<Long> STARTED_AT_NANOS = new ThreadLocal<>();

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(
                    DocumentHubExecutionUnitConfiguration.class, PROFILE);
        } catch (ContainerInitializationException e) {
            throw new IllegalStateException("Could not initialize the document hub context for Lambda", e);
        }
        // 기본 접근 로그(Apache combined)는 클라이언트 IP, 브라우저 정보, 문서 ID가 든 실제 경로를 남긴다. 끄고 최소 항목만 남긴다.
        HANDLER.setLogFormatter(new OperationalAccessLine());
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        String alias = aliasOf(context);
        if (WEB_ALIAS.equals(alias)) {
            STARTED_AT_NANOS.set(System.nanoTime());
            try {
                byte[] event = input.readAllBytes();
                JsonNode root = wellFormedEvent(event);
                if (!escapesAreValid(root)) {
                    // 컨테이너는 깨진 퍼센트 부호에서 요청을 만들지 못하고 주소를 로그에 남긴다. 컨테이너에 넘기지 않고 거절한다.
                    refuseBrokenEscape(root, output);
                    return;
                }
                HANDLER.proxyStream(new ByteArrayInputStream(event), output, context);
            } finally {
                STARTED_AT_NANOS.remove();
            }
            return;
        }
        if (MCP_ALIAS.equals(alias)) {
            aiEntry().answer(context.getInvokedFunctionArn(), input, output);
            return;
        }
        throw new IllegalStateException("Document hub invocation through an unknown or missing alias is refused");
    }

    /**
     * 컨테이너는 이벤트 JSON 파싱 실패 때 파서 메시지를 그대로 로그에 남긴다. 그 메시지에는 잘못된 토큰 원문이 들어간다.
     * 그래서 JSON 문법만 컨테이너 앞에서 먼저 확인한다. 항목 형식까지 확인하지는 않는다. 실패하면 원문 없이 거절한다.
     */
    static JsonNode wellFormedEvent(byte[] bytes) throws IOException {
        try {
            return JSON.readTree(bytes);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Document hub event is not well-formed JSON");
        }
    }

    /** 경로와 질의 값에 깨진 퍼센트 부호({@code %}와 뒤의 16진수 두 글자)가 있는지 본다. */
    static boolean escapesAreValid(JsonNode root) {
        return valuesAreValid(root.path("path"))
                && valuesAreValid(root.path("queryStringParameters"))
                && valuesAreValid(root.path("multiValueQueryStringParameters"));
    }

    private static boolean valuesAreValid(JsonNode node) {
        if (node.isString()) {
            return percentEscapesAreWhole(node.asString());
        }
        for (JsonNode child : node) {
            if (!valuesAreValid(child)) {
                return false;
            }
        }
        return true;
    }

    static boolean percentEscapesAreWhole(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != '%') {
                continue;
            }
            if (i + 2 >= text.length() || !isHex(text.charAt(i + 1)) || !isHex(text.charAt(i + 2))) {
                return false;
            }
            i += 2;
        }
        return true;
    }

    private static boolean isHex(char c) {
        return c < 128 && Character.digit(c, 16) >= 0;
    }

    /** API Gateway 형식의 400 응답. 본문은 계약의 INVALID_REQUEST 그대로다. CORS 머리말과 접근 로그 한 줄을 남긴다. */
    private static void refuseBrokenEscape(JsonNode root, OutputStream output) throws IOException {
        long started = System.nanoTime();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.putAll(corsHeaders(originOf(root)));
        output.write(JSON.writeValueAsBytes(Map.of(
                "statusCode", 400,
                "headers", headers,
                "body", INVALID_REQUEST_BODY,
                "isBase64Encoded", false)));
        LOG.info("access method={} path=UNMATCHED status=400 elapsedMs={}",
                methodOf(root), (System.nanoTime() - started) / 1_000_000);
    }

    private static Map<String, String> corsHeaders(String origin) {
        if (origin == null || !allowedOrigins().contains(origin)) {
            return Map.of();
        }
        return Map.of("Access-Control-Allow-Origin", origin, "Vary", "Origin");
    }

    private static List<String> allowedOrigins() {
        return WebApplicationContextUtils.getRequiredWebApplicationContext(HANDLER.getServletContext())
                .getBean(DocumentHubUnitSettings.class).allowedOrigins();
    }

    private static String originOf(JsonNode root) {
        for (Map.Entry<String, JsonNode> header : root.path("headers").properties()) {
            if (header.getKey().equalsIgnoreCase("Origin") && header.getValue().isString()) {
                return header.getValue().asString();
            }
        }
        return null;
    }

    /** 로그에는 HTTP 메서드 이름만 남긴다. 알 수 없는 값은 UNKNOWN으로 쓴다. */
    private static String methodOf(JsonNode root) {
        String method = root.path("httpMethod").asString("");
        return method.matches("[A-Z]{3,7}") ? method : "UNKNOWN";
    }

    private static DocumentHubAiEntry aiEntry() {
        return WebApplicationContextUtils.getRequiredWebApplicationContext(HANDLER.getServletContext())
                .getBean(DocumentHubAiEntry.class);
    }

    /**
     * 웹 요청 한 줄: 메서드, 경로 틀(문서 ID 자리는 {@code {documentId}}), 응답 코드, 걸린 밀리초.
     * 클라이언트 IP, 브라우저 정보, 본문, 검색어, 토큰, 계정·문서 ID는 넣지 않는다.
     * 경로 틀을 정하지 못한 요청(예: 경로 일치 전 거절)은 원래 경로 대신 {@code UNMATCHED}로 남긴다.
     */
    static final class OperationalAccessLine implements LogFormatter<HttpServletRequest, AwsHttpServletResponse> {

        @Override
        public String format(HttpServletRequest request, AwsHttpServletResponse response, SecurityContext securityContext) {
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            Long started = STARTED_AT_NANOS.get();
            long elapsedMs = started == null ? -1 : (System.nanoTime() - started) / 1_000_000;
            return "access method=" + request.getMethod()
                    + " path=" + (pattern == null ? "UNMATCHED" : pattern)
                    + " status=" + response.getStatus()
                    + " elapsedMs=" + elapsedMs;
        }
    }

    /**
     * {@code arn:aws:lambda:<지역>:<계정>:function:<이름>:<별칭>}의 별칭. 별칭이 없으면 null.
     * {@code $LATEST}나 버전 번호는 별칭이 아니므로 그대로 돌려주고, 호출하는 쪽에서 맞지 않는 값으로 거부된다.
     */
    static String aliasOf(Context context) {
        if (context == null || context.getInvokedFunctionArn() == null) {
            return null;
        }
        String[] parts = context.getInvokedFunctionArn().split(":", -1);
        return parts.length == 8 ? parts[7] : null;
    }
}
