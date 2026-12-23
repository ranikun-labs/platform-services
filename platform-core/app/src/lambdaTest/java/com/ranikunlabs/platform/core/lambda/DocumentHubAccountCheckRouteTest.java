package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.ranikunlabs.platform.documenthub.adapter.http.AccountRejectedException;
import com.ranikunlabs.platform.documenthub.adapter.identity.IdentityCurrentAccount;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 진짜 핸들러로 별칭 구분을 확인하고, 문서 허브 쪽 호출 코드를 그대로 이어 두 쪽의 약속이 맞는지 본다.
 */
class DocumentHubAccountCheckRouteTest {

    private static final String FUNCTION = "arn:aws:lambda:ap-northeast-2:000000000000:function:identity-function";
    private static final String HUB = FUNCTION + ":document-hub";
    private static final String UNAVAILABLE = "{\"error\":\"TEMPORARILY_UNAVAILABLE\"}";

    private final UUID account = UUID.randomUUID();

    @BeforeAll
    static void setUp() {
        StreamLambdaHandlerTest.applyEnvironment();
    }

    @BeforeEach
    void reset() {
        LambdaRateLimitProbe.reset();
    }

    @Test
    void theHubLearnsTheAccountThroughItsAlias() {
        var hub = hub();
        assertThatThrownBy(() -> hub.verify("Bearer " + token())).isInstanceOfSatisfying(AccountRejectedException.class,
                e -> assertThat(e.reason()).isEqualTo(AccountRejectedException.Reason.DEV_AI_NOT_GRANTED));

        grant();
        assertThat(hub.verify("Bearer " + token())).isEqualTo(new AccountId(account));
        assertThatThrownBy(() -> hub.verify("Bearer x")).isInstanceOfSatisfying(AccountRejectedException.class,
                e -> assertThat(e.reason()).isEqualTo(AccountRejectedException.Reason.UNAUTHENTICATED));
    }

    /** 다른 별칭, 별칭 없는 호출, 비슷한 이름은 전과 같이 HTTP 처리로 간다. 확인 요청을 보내도 계정이 나오지 않는다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {FUNCTION, FUNCTION + ":live", FUNCTION + ":$LATEST", FUNCTION + ":7", FUNCTION + ":Document-Hub",
            FUNCTION + ":document-hub:x", "document-hub"})
    void noOtherWayInReachesTheCheck(String arn) throws Exception {
        grant();
        assertThat(invoke(arn, request())).doesNotContain(account.toString()).contains("statusCode");
        assertThat(invoke(arn, ApiGatewayIpRateLimitTest.event("/no-such-route",
                ApiGatewayIpRateLimitTest.identity("203.0.113.7"), ApiGatewayIpRateLimitTest.jsonHeaders())))
                .contains("\"statusCode\":404");
    }

    /** 허브 별칭으로는 로그인 API에 닿지 않는다. */
    @Test
    void theHubAliasNeverReachesTheLoginApi() throws Exception {
        String login = ApiGatewayIpRateLimitTest.event(ApiGatewayIpRateLimitTest.LOGIN,
                ApiGatewayIpRateLimitTest.identity("203.0.113.7"), ApiGatewayIpRateLimitTest.jsonHeaders());
        assertThat(invoke(HUB, login)).isEqualTo(UNAVAILABLE);
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();
        invoke(FUNCTION + ":live", login);
        assertThat(LambdaRateLimitProbe.attemptedKeys()).hasSize(1);
    }

    @Test
    void switchedOffTheAliasAnswersUnavailableAndOtherCallsDoNotEvenLookItUp() throws Exception {
        var out = new ByteArrayOutputStream();
        var input = new ByteArrayInputStream(request().getBytes(StandardCharsets.UTF_8));
        assertThat(DocumentHubAccountCheckRoute.handle(context(HUB), input, out, () -> null)).isTrue();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(UNAVAILABLE);

        out.reset();
        assertThat(DocumentHubAccountCheckRoute.handle(context(FUNCTION + ":live"), input, out, () -> {
            throw new AssertionError("must not be looked up");
        })).isFalse();
        assertThat(DocumentHubAccountCheckRoute.handle(null, input, out, () -> null)).isFalse();
        assertThat(out.size()).isZero();
    }

    /** 허브가 다른 함수 별칭을 부르게 되면 계정 대신 503이 나온다. */
    @Test
    void theHubRefusesAnHttpShapedAnswer() {
        grant();
        var misrouted = new IdentityCurrentAccount("identity-function", () -> lambda(FUNCTION + ":live"));
        assertThatThrownBy(() -> misrouted.verify("Bearer " + token())).isInstanceOf(DocumentHubException.class);
    }

    private static IdentityCurrentAccount hub() {
        return new IdentityCurrentAccount("identity-function", () -> lambda(null));
    }

    /** @param fixedArn null이면 요청에 적힌 함수와 별칭을 그대로 쓴다 */
    private static LambdaClient lambda(String fixedArn) {
        return (LambdaClient) Proxy.newProxyInstance(LambdaClient.class.getClassLoader(), new Class<?>[] {LambdaClient.class},
                (proxy, method, args) -> {
                    InvokeRequest request = (InvokeRequest) args[0];
                    String arn = fixedArn != null ? fixedArn
                            : FUNCTION.replace("identity-function", request.functionName()) + ":" + request.qualifier();
                    return InvokeResponse.builder().statusCode(200)
                            .payload(SdkBytes.fromUtf8String(invoke(arn, request.payload().asUtf8String()))).build();
                });
    }

    private void grant() {
        LambdaRateLimitProbe.putAccount(Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"),
                "version", AttributeValue.builder().n("1").build(), "devAiAccess", s("GRANTED")));
    }

    private String request() {
        return "{\"authorization\":\"Bearer " + token() + "\"}";
    }

    private String token() {
        byte[] key = new LambdaTestStubConfiguration().lambdaTestSecretFetcher().fetch("lambda-test/signing");
        return new DevAiJwtAccessTokenIssuer(() -> key, "https://auth.example.invalid", "lambda-test", Clock.systemUTC())
                .issue(account, LoginEvidence.NONE).value();
    }

    private static String invoke(String arn, String event) throws Exception {
        var out = new ByteArrayOutputStream();
        new StreamLambdaHandler().handleRequest(new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)), out, context(arn));
        return out.toString(StandardCharsets.UTF_8);
    }

    private static Context context(String arn) {
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getInvokedFunctionArn" -> arn;
                    case "getAwsRequestId" -> "test-request";
                    case "getRemainingTimeInMillis", "getMemoryLimitInMB" -> 1024;
                    default -> null;
                });
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
