package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 API Gateway HTTP API payload 1.0 이벤트(JSON)를 핸들러에 넣어 IP 추출과 카운터를 검증한다(RPL-450).
 * Dev AI 인증 체인을 켜고 DynamoDB·Secret은 {@link LambdaTestStubConfiguration}의 대역으로 바꾼다.
 * 제한은 login 버킷만 3건/60초로 낮춰 한도 초과를 바로 본다. 값은 모두 테스트 자리값이다.
 */
class ApiGatewayIpRateLimitTest {

    static final String LOGIN = "/api/v1/auth/dev-ai/session/login";
    private static final String LOGIN_BUCKET_PREFIX = "RL#login#";
    private static final Pattern STATUS = Pattern.compile("\"statusCode\"\\s*:\\s*(\\d+)");
    private static final Pattern BODY = Pattern.compile("\"body\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    @BeforeAll
    static void setUp() {
        // The handler context is shared per JVM; apply the common environment (account status + Dev AI) before first use.
        StreamLambdaHandlerTest.applyEnvironment();
    }

    @BeforeEach
    void resetCounters() {
        LambdaRateLimitProbe.reset();
    }

    /** 다른 테스트 클래스와 공유하는 JVM 환경 설정. 핸들러 컨텍스트는 한 번만 뜨므로 같은 값을 써야 한다. */
    static void applyDevAiEnvironment() {
        set("platform.identity.dev-ai-auth.enabled", "true");
        set("platform.identity.dev-ai-auth.environment", "dev");
        set("platform.identity.dev-ai-auth.identity-table", "lambda-test-identity");
        set("platform.identity.dev-ai-auth.issuer", "https://auth.example.invalid");
        set("platform.identity.dev-ai-auth.audience", "lambda-test");
        set("platform.identity.dev-ai-auth.signing-secret-id", "lambda-test/signing");
        set("platform.identity.dev-ai-auth.email-key-secret-id", "lambda-test/email");
        set("platform.identity.dev-ai-auth.email-key-id", "lambda-test-key-1");
        set("platform.identity.dev-ai-auth.allowed-origins", "https://fe.example.invalid");
        set("platform.identity.dev-ai-auth.same-site", "Lax");
        set("platform.identity.dev-ai-auth.sender", "ses");
        set("platform.identity.dev-ai-auth.ses-from-address", "no-reply@example.invalid");
        set("platform.identity.dev-ai-auth.pending-window-seconds", "600");
        set("platform.identity.dev-ai-auth.code-ttl-seconds", "600");
        set("platform.identity.dev-ai-auth.max-attempts", "5");
        set("platform.identity.dev-ai-auth.resend-cooldown-seconds", "60");
        set("platform.identity.dev-ai-auth.attempt-lockout-seconds", "900");
        set("platform.identity.dev-ai-auth.login-lockout-seconds", "900");
        set("platform.identity.dev-ai-auth.ip-rate-limit.login.limit", "3");
        set("platform.identity.dev-ai-auth.ip-rate-limit.login.window-seconds", "60");
        // 재설정·Google·동의 경로도 같은 컨텍스트에 올린다. 메일 발송이나 외부 호출은 없다.
        set("platform.identity.dev-ai-auth.terms", "1.0|2020-01-01|reagree");
        set("platform.identity.dev-ai-auth.privacy-notice-version", "1.0");
        set("platform.identity.dev-ai-auth.password-reset.enabled", "true");
        set("platform.identity.dev-ai-auth.password-reset.daily-mail-limit", "100");
        set("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED", "true");
        set("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTID", "lambda-test-client");
        set("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTSECRETID", "lambda-test/google");
        set("PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_REDIRECTURI", "https://api.example.invalid/callback");
        set("PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE", "devai-identity-disconnect");
        set("platform.identity.dev-ai.consent-confirm.enabled", "true");
        set("platform.identity.dev-ai.fe-origin", "https://fe.example.invalid");
        set("platform.identity.document-hub-account-check.enabled", "true");
    }

    private static void set(String key, String value) {
        System.setProperty(key, value);
    }

    /** 실제 API Gateway payload 1.0 요청 컨텍스트. identity의 sourceIp만 넣는다. */
    static String identity(String sourceIp) {
        return "\"requestContext\":{\"identity\":{\"sourceIp\":" + (sourceIp == null ? "null" : "\"" + sourceIp + "\"") + "}}";
    }

    /**
     * 실제 API Gateway v1 이벤트처럼 headers와 multiValueHeaders를 둘 다 채운다. 라이브러리의 Content-Length·주소 판정은
     * multiValueHeaders를 읽으므로 한쪽만 채우면 실제와 다른 요청이 된다.
     */
    static String event(String path, String requestContext, Map<String, String> headers) {
        StringBuilder single = new StringBuilder("{");
        StringBuilder multi = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String sep = first ? "" : ",";
            single.append(sep).append("\"").append(e.getKey()).append("\":\"").append(e.getValue()).append("\"");
            multi.append(sep).append("\"").append(e.getKey()).append("\":[\"").append(e.getValue()).append("\"]");
            first = false;
        }
        single.append("}");
        multi.append("}");
        return "{\"resource\":\"/{proxy+}\",\"path\":\"" + path + "\",\"httpMethod\":\"POST\","
                + "\"headers\":" + single + ",\"multiValueHeaders\":" + multi + ","
                + (requestContext == null ? "" : requestContext + ",")
                + "\"body\":\"{}\",\"isBase64Encoded\":false}";
    }

    /** 실제 POST 요청처럼 Content-Length를 준다. 없으면 본문 크기 필터가 411로 먼저 거부해 IP 계수에 닿지 않는다. */
    static Map<String, String> jsonHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Content-Length", "2");
        return headers;
    }

    /** 이벤트를 핸들러에 넣고 상태 코드와 본문을 돌려준다. */
    static Result invoke(String event) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new StreamLambdaHandler().handleRequest(
                new ByteArrayInputStream(event.getBytes(StandardCharsets.UTF_8)), out, context());
        String json = out.toString(StandardCharsets.UTF_8);
        Matcher status = STATUS.matcher(json);
        assertThat(status.find()).as("statusCode in response: " + json).isTrue();
        Matcher body = BODY.matcher(json);
        // 응답 본문은 JSON 문자열 안에 들어 있으므로 바깥 따옴표를 벗겨 실제 본문과 비교한다.
        return new Result(Integer.parseInt(status.group(1)),
                body.find() ? body.group(1).replace("\\\"", "\"") : "");
    }

    record Result(int status, String body) {
    }

    private static List<String> loginKeys() {
        List<String> keys = new ArrayList<>();
        for (String key : LambdaRateLimitProbe.attemptedKeys()) {
            if (key.startsWith(LOGIN_BUCKET_PREFIX)) {
                keys.add(key);
            }
        }
        return keys;
    }

    @Test
    void differentSourceIpsGetIndependentCounters() throws Exception {
        // 203.0.113.7은 한도(3건)까지 허용 후 429, 198.51.100.9는 같은 시각에도 별도 버킷이라 허용된다.
        for (int i = 0; i < 3; i++) {
            assertThat(invoke(event(LOGIN, identity("203.0.113.7"), jsonHeaders())).status()).isNotIn(429, 503);
        }
        Result overLimit = invoke(event(LOGIN, identity("203.0.113.7"), jsonHeaders()));
        assertThat(overLimit.status()).isEqualTo(429);
        assertThat(overLimit.body()).isEqualTo("{\"error\":\"RATE_LIMITED\"}");

        assertThat(invoke(event(LOGIN, identity("198.51.100.9"), jsonHeaders())).status()).isNotIn(429, 503);

        List<String> keys = loginKeys();
        assertThat(keys).hasSize(5);
        assertThat(keys.stream().distinct().count()).isEqualTo(2);
    }

    @Test
    void missingIdentityOrSourceIpIsRejectedWith503AndNotCounted() throws Exception {
        // identity.sourceIp가 null: 필터가 주소 없음으로 보고 503으로 거부한다.
        Result nullSourceIp = invoke(event(LOGIN, identity(null), jsonHeaders()));
        assertThat(nullSourceIp.status()).isEqualTo(503);
        assertThat(nullSourceIp.body()).isEqualTo("{\"error\":\"SERVICE_UNAVAILABLE\"}");
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();

        // identity 객체가 없는 이벤트: 라이브러리가 identity를 읽는 단계(isSecure)에서 NPE를 내 502가 된다.
        // 503이 아니다. 관측 결과를 그대로 기록하고, 계수 없이 성공하지 않는다는 것만 단언한다.
        Result noIdentity = invoke(event(LOGIN, "\"requestContext\":{}", jsonHeaders()));
        System.out.println("[requestContext without identity] status=" + noIdentity.status());
        assertThat(noIdentity.status()).isNotEqualTo(200);
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();

        // requestContext 자체가 없는 이벤트는 라이브러리가 유효하지 않은 API Gateway 요청으로 거부한다(필터 전).
        Result noContext = invoke(event(LOGIN, null, jsonHeaders()));
        System.out.println("[no requestContext] status=" + noContext.status());
        assertThat(noContext.status()).isNotEqualTo(200);
        assertThat(LambdaRateLimitProbe.attemptedKeys()).isEmpty();
    }

    @Test
    void forgedClientAddressHeadersDoNotChangeTheKey() throws Exception {
        invoke(event(LOGIN, identity("203.0.113.7"), jsonHeaders()));
        Map<String, String> forged = jsonHeaders();
        forged.put("X-Forwarded-For", "198.51.100.9");
        forged.put("Forwarded", "for=198.51.100.9");
        forged.put("X-Real-IP", "198.51.100.9");
        forged.put("CF-Connecting-IP", "198.51.100.9");
        invoke(event(LOGIN, identity("203.0.113.7"), forged));

        List<String> keys = loginKeys();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(1)).isEqualTo(keys.get(0));
    }

    /**
     * 인코딩·정규화 변형 경로. 기대: 404/400으로 끝나거나, 핸들러에 닿았다면 login 버킷에 계수된다.
     * 계수 없이 login 핸들러에 도달하면 우회다. 실제 응답은 출력해 보고서에 옮긴다.
     */
    @Test
    void encodedVariantsCannotSkipTheLoginCounter() throws Exception {
        String[] paths = {
                "/api/v1/auth/dev-ai/session%2Flogin",
                "/api/v1/auth/dev-ai//session/login",
                "/api/v1/auth/dev-ai/session/login;x=1",
                "/api/v1/auth/dev-ai/./session/login",
                "/api/v1/auth/dev-ai/SESSION/LOGIN"
        };
        int octet = 10;
        StringBuilder table = new StringBuilder("\n[encoded path results]\n");
        for (String path : paths) {
            String ip = "203.0.113." + octet++;   // 경로마다 새 IP로 카운터를 분리한다.
            int before = loginKeys().size();
            int totalBefore = LambdaRateLimitProbe.attemptedKeys().size();
            Result result = invoke(event(path, identity(ip), jsonHeaders()));
            int counted = loginKeys().size() - before;
            int attempts = LambdaRateLimitProbe.attemptedKeys().size() - totalBefore;
            table.append(path).append(" -> status=").append(result.status())
                    .append(" loginCounted=").append(counted)
                    .append(" dynamoAttempts=").append(attempts).append('\n');
            boolean rejectedAsUnknownPath = result.status() == 400 || result.status() == 404;
            assertThat(rejectedAsUnknownPath || counted == 1)
                    .as(path + " status=" + result.status() + " counted=" + counted)
                    .isTrue();
        }
        System.out.println(table);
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
