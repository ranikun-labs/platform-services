package com.ranikunlabs.platform.executionunit.documenthub;

import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.ranikunlabs.platform.documenthub.adapter.ai.DocumentHubAiEntry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.springframework.web.context.support.WebApplicationContextUtils;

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

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(
                    DocumentHubExecutionUnitConfiguration.class, PROFILE);
        } catch (ContainerInitializationException e) {
            throw new IllegalStateException("Could not initialize the document hub context for Lambda", e);
        }
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        String alias = aliasOf(context);
        if (WEB_ALIAS.equals(alias)) {
            HANDLER.proxyStream(input, output, context);
            return;
        }
        if (MCP_ALIAS.equals(alias)) {
            aiEntry().answer(context.getInvokedFunctionArn(), input, output);
            return;
        }
        throw new IllegalStateException("Document hub invocation through an unknown or missing alias is refused");
    }

    private static DocumentHubAiEntry aiEntry() {
        return WebApplicationContextUtils.getRequiredWebApplicationContext(HANDLER.getServletContext())
                .getBean(DocumentHubAiEntry.class);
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
