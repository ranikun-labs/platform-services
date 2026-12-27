package com.ranikunlabs.platform.identity.adapter.accountcheck;

import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * 문서 허브가 직접 부르는 본인 확인. HTTP 경로가 아니라 Lambda의 전용 별칭({@link #ALIAS})으로만 닿는다.
 *
 * <p>요청은 {@code {"authorization":"<Authorization 헤더 값>"}}, 응답은 {@code {"accountId":"<UUID>"}} 또는
 * {@code {"error":"<코드>"}}뿐이다. 판정은 {@link DevAiAccessCheck}가 한다. 토큰과 계정 번호는 로그에 남기지 않는다.
 */
public final class DocumentHubAccountCheck {

    /** 이 확인만 하는 Lambda 별칭 이름. 이 별칭으로 온 호출은 로그인 API에 닿지 않는다. */
    public static final String ALIAS = "document-hub";

    static final String UNAUTHENTICATED = "UNAUTHENTICATED";
    static final String NOT_GRANTED = "DEV_AI_NOT_GRANTED";
    static final String UNAVAILABLE = "TEMPORARILY_UNAVAILABLE";
    static final int MAX_REQUEST_BYTES = 16 * 1024;

    private static final Logger LOG = LoggerFactory.getLogger(DocumentHubAccountCheck.class);
    private static final String AUTHORIZATION = "authorization";
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final DevAiAccessCheck access;

    public DocumentHubAccountCheck(DevAiAccessCheck access) {
        this.access = Objects.requireNonNull(access);
    }

    public void answer(InputStream request, OutputStream response) throws IOException {
        response.write(decide(request).getBytes(StandardCharsets.UTF_8));
    }

    /** 확인이 꺼져 있을 때의 답. 허브는 이 답을 503으로 바꾼다. */
    public static void answerUnavailable(OutputStream response) throws IOException {
        response.write(error(UNAVAILABLE).getBytes(StandardCharsets.UTF_8));
    }

    private String decide(InputStream request) {
        try {
            String authorization = authorization(request.readNBytes(MAX_REQUEST_BYTES + 1));
            if (authorization == null) {
                // 허브가 약속한 형식이 아니다. 이용자의 로그인 문제로 돌리지 않는다.
                LOG.warn("document hub account check received a malformed request");
                return error(UNAVAILABLE);
            }
            return switch (access.check(authorization)) {
                case DevAiAccessCheck.Allowed allowed -> "{\"accountId\":\"" + allowed.token().accountId() + "\"}";
                case DevAiAccessCheck.Denied denied -> error(switch (denied.reason()) {
                    case UNAUTHENTICATED -> UNAUTHENTICATED;
                    case NOT_GRANTED -> NOT_GRANTED;
                    case UNAVAILABLE -> UNAVAILABLE;
                });
            };
        } catch (IOException | RuntimeException failure) {
            // 메시지에 토큰이나 계정 번호가 섞일 수 있어 종류만 남긴다.
            LOG.warn("document hub account check failed ({})", failure.getClass().getSimpleName());
            return error(UNAVAILABLE);
        }
    }

    /** @return 형식이 다르면 null */
    private static String authorization(byte[] bytes) {
        if (bytes.length > MAX_REQUEST_BYTES) {
            return null;
        }
        try {
            JsonNode root = STRICT_JSON.readTree(bytes);
            JsonNode value = root.isObject() && root.size() == 1 ? root.get(AUTHORIZATION) : null;
            return value != null && value.isString() ? value.stringValue() : null;
        } catch (JacksonException malformed) {
            return null;
        }
    }

    private static String error(String code) {
        return "{\"error\":\"" + code + "\"}";
    }
}
