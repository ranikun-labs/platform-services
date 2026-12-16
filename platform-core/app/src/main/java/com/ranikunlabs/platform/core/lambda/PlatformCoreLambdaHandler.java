package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.ranikunlabs.platform.core.PlatformCoreApplication;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * RPL-536 POC 전용 Lambda 진입점. 기존 PlatformCoreApplication 을 그대로 띄우고
 * API Gateway(REST v1 proxy) 이벤트를 서블릿 요청으로 변환한다.
 * Spring Context 는 정적 초기화에서 만들어 SnapStart 스냅샷에 포함되게 한다.
 * ECS(bootJar) 실행 경로는 이 클래스를 사용하지 않는다.
 */
public class PlatformCoreLambdaHandler implements RequestStreamHandler {

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(PlatformCoreApplication.class);
        } catch (ContainerInitializationException e) {
            throw new IllegalStateException("Platform Core Lambda 초기화 실패", e);
        }
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        HANDLER.proxyStream(input, output, context);
    }
}
