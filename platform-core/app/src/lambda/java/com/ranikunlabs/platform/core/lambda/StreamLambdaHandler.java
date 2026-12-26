package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.ranikunlabs.platform.core.PlatformCoreApplication;
import com.ranikunlabs.platform.identity.adapter.accountcheck.DocumentHubAccountCheck;
import org.springframework.web.context.support.WebApplicationContextUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * AWS Lambda entry point for Platform Core (API Gateway proxy events, java21, SnapStart).
 *
 * <p>Handler: {@code com.ranikunlabs.platform.core.lambda.StreamLambdaHandler::handleRequest}.
 * The {@code lambda} Spring profile is forced here, so no SPRING_PROFILES_ACTIVE is needed.
 *
 * <p>SnapStart rules. The Spring context is built once during Lambda init and that state is snapshotted, then
 * restored for many execution environments. Therefore:
 * <ul>
 *   <li>Do not read secrets in a static initializer or a bean constructor and keep them in fields beyond
 *       what the snapshot may safely share. Prefer resolving them per invocation or after restore.</li>
 *   <li>Do not create {@code SecureRandom}, UUID seeds, or nonces at init and reuse them. Restored copies would
 *       share the same state. Generate them per request.</li>
 *   <li>Do not hold open network connections made at init. The DynamoDB client is created lazily, and the SDK
 *       connection pool must be treated as stale after restore. Eager connection checks belong after restore.</li>
 *   <li>Environment variable values read during init are fixed in the snapshot. Changing them requires a new
 *       function version.</li>
 * </ul>
 * No CRaC hook is registered yet. Add one only when a concrete init-phase secret, seed, or connection appears.
 */
public class StreamLambdaHandler implements RequestStreamHandler {

    static final String LAMBDA_PROFILE = "lambda";

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(PlatformCoreApplication.class, LAMBDA_PROFILE);
        } catch (ContainerInitializationException e) {
            // Fail the init phase loudly so the deployment never serves with a half-built context.
            throw new IllegalStateException("Could not initialize the Spring context for Lambda", e);
        }
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        if (DocumentHubAccountCheckRoute.handle(context, input, output, StreamLambdaHandler::documentHubAccountCheck)) {
            return;
        }
        HANDLER.proxyStream(input, output, context);
    }

    /** Null while the check is switched off (the default). Looked up only for calls through the document hub alias. */
    private static DocumentHubAccountCheck documentHubAccountCheck() {
        return WebApplicationContextUtils.getRequiredWebApplicationContext(HANDLER.getServletContext())
                .getBeanProvider(DocumentHubAccountCheck.class).getIfAvailable();
    }
}
