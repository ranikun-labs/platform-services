package com.ranikunlabs.platform.documenthub.adapter.identity;

import com.ranikunlabs.platform.documenthub.adapter.http.AccountRejectedException;
import com.ranikunlabs.platform.documenthub.adapter.http.AccountRejectedException.Reason;
import com.ranikunlabs.platform.documenthub.adapter.http.CurrentAccount;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.LambdaClientBuilder;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Identity의 문서 허브 전용 별칭을 요청마다 불러 계정을 확인한다. 결과를 저장해 두지 않는다.
 *
 * <p>확인된 계정이 아니면 절대 통과시키지 않는다. 로그인 문제와 이용 권한 없음은 Identity가 그렇게 답했을 때만 돌려주고,
 * 호출 실패, 시간 초과, 약속과 다른 응답은 모두 {@code TEMPORARILY_UNAVAILABLE}(503)이다.
 * 토큰과 계정 번호, SDK 메시지는 로그와 예외에 담지 않는다.
 */
public final class IdentityCurrentAccount implements CurrentAccount {

    /** Identity 쪽 {@code DocumentHubAccountCheck.ALIAS}와 같은 값. 다르면 앱의 연결 시험이 실패한다. */
    static final String ALIAS = "document-hub";
    /** 다시 시도하는 시간까지 합한 상한. 허브의 실행 제한(최대 29초) 안에서 문서 처리에 쓸 시간을 남긴다. */
    static final Duration TIMEOUT = Duration.ofSeconds(8);

    private static final Logger LOG = LoggerFactory.getLogger(IdentityCurrentAccount.class);
    /** Identity가 받는 토큰 최대 길이(4096)에 "Bearer "를 더한 값. */
    private static final int MAX_AUTHORIZATION_LENGTH = 4096 + 7;
    private static final int MAX_RESPONSE_BYTES = 256;
    private static final Pattern FUNCTION_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final String functionName;
    private final Supplier<LambdaClient> clientFactory;
    private volatile LambdaClient client;

    /** 지역과 자격증명은 처음 확인할 때 SDK가 실행 환경에서 찾는다. 만드는 때에는 연결하지 않는다(SnapStart). */
    public IdentityCurrentAccount(String functionName) {
        this(functionName, () -> clientBuilder(TIMEOUT).build());
    }

    /**
     * @param functionName 별칭을 뺀 함수 이름. 별칭은 설정으로 바꿀 수 없다.
     */
    public IdentityCurrentAccount(String functionName, Supplier<LambdaClient> clientFactory) {
        if (functionName == null || !FUNCTION_NAME.matcher(functionName).matches()) {
            throw new IllegalArgumentException("Identity function name is required without an alias");
        }
        this.functionName = functionName;
        this.clientFactory = Objects.requireNonNull(clientFactory, "clientFactory");
    }

    @Override
    public AccountId verify(String authorization) {
        if (authorization == null || authorization.isBlank() || authorization.length() > MAX_AUTHORIZATION_LENGTH) {
            throw new AccountRejectedException(Reason.UNAUTHENTICATED);
        }
        JsonNode answer = parse(invoke(authorization));
        JsonNode accountId = answer.get("accountId");
        if (accountId != null) {
            return accountId(accountId);
        }
        JsonNode error = answer.get("error");
        throw switch (error != null && error.isString() ? error.stringValue() : "") {
            case "UNAUTHENTICATED" -> new AccountRejectedException(Reason.UNAUTHENTICATED);
            case "DEV_AI_NOT_GRANTED" -> new AccountRejectedException(Reason.DEV_AI_NOT_GRANTED);
            // 꺼져 있거나 Identity가 판정하지 못했다.
            case "TEMPORARILY_UNAVAILABLE" -> unavailable("identity could not decide");
            default -> unavailable("unexpected answer");
        };
    }

    private byte[] invoke(String authorization) {
        InvokeResponse response;
        try {
            response = client().invoke(InvokeRequest.builder()
                    .functionName(functionName).qualifier(ALIAS).invocationType(InvocationType.REQUEST_RESPONSE)
                    .payload(SdkBytes.fromByteArray(STRICT_JSON.writeValueAsBytes(Map.of("authorization", authorization))))
                    .build());
        } catch (SdkException failure) {
            throw unavailable(failure.getClass().getSimpleName());
        }
        // 함수가 실패해도 상태 코드는 200이다. 두 가지를 모두 본다.
        if (response.functionError() != null || response.statusCode() == null || response.statusCode() != 200
                || response.payload() == null) {
            throw unavailable("function error");
        }
        return response.payload().asByteArray();
    }

    /** 항목이 정확히 하나인 객체만 받는다. 계정과 오류가 함께 오면 어느 쪽도 믿지 않는다. */
    private static JsonNode parse(byte[] payload) {
        if (payload.length > MAX_RESPONSE_BYTES) {
            throw unavailable("answer too long");
        }
        try {
            JsonNode root = STRICT_JSON.readTree(payload);
            if (root.isObject() && root.size() == 1) {
                return root;
            }
        } catch (JacksonException malformed) {
            throw unavailable("malformed answer");
        }
        throw unavailable("malformed answer");
    }

    private static AccountId accountId(JsonNode node) {
        try {
            if (node.isString()) {
                UUID value = UUID.fromString(node.stringValue());
                if (value.toString().equals(node.stringValue())) {
                    return new AccountId(value);
                }
            }
        } catch (IllegalArgumentException malformed) {
            throw unavailable("malformed account");
        }
        throw unavailable("malformed account");
    }

    /** @param cause 고정된 문구나 예외 종류만 넣는다. */
    private static DocumentHubException unavailable(String cause) {
        LOG.warn("Account check unavailable ({})", cause);
        return new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
    }

    private LambdaClient client() {
        LambdaClient value = client;
        if (value == null) {
            synchronized (this) {
                value = client;
                if (value == null) {
                    client = value = clientFactory.get();
                }
            }
        }
        return value;
    }

    /** 확인은 읽기만 하므로 한 번 다시 시도해도 안전하다. 쉬던 연결이 끊긴 경우를 살린다. */
    static LambdaClientBuilder clientBuilder(Duration timeout) {
        return LambdaClient.builder().overrideConfiguration(override -> override.apiCallTimeout(timeout)
                .retryStrategy(retry -> retry.maxAttempts(2)));
    }
}
