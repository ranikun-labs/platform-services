package com.ranikunlabs.platform.documenthub.adapter.json;

import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 웹과 AI 진입이 함께 쓰는 엄격한 JSON 객체 입력. 모르는 항목, 두 번 보낸 항목, 다른 형식은 모두 거부한다.
 * 오류에는 계약에 있는 항목 이름만 적는다. 모르는 항목의 이름은 사용자가 보낸 값이라 적지 않는다.
 */
public final class JsonInput {

    /** JSON에서 한 글자가 최대 6배로 늘 수 있어, 허용하는 본문 100KiB보다 크게 잡는다. */
    public static final int MAX_BYTES = 640 * 1024;

    /** 앱 설정이 바뀌어도 엄격함이 달라지지 않도록 전용으로 둔다. */
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    /** {@code UUID.fromString}은 "1-1-1-1-1"도 받는다. */
    private static final Pattern UUID_SHAPE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final JsonNode root;

    private JsonInput(JsonNode root) {
        this.root = root;
    }

    public static JsonInput parse(byte[] bytes, Set<String> required, Set<String> optional) {
        JsonNode root;
        try {
            root = STRICT_JSON.readTree(bytes);
        } catch (JacksonException exception) {
            // 원인 메시지에는 본문 일부가 들어 있어 이어 붙이지 않는다.
            throw invalid();
        }
        return checked(root, required, optional);
    }

    private static JsonInput checked(JsonNode root, Set<String> required, Set<String> optional) {
        if (!root.isObject()) {
            throw invalid();
        }
        for (String name : root.propertyNames()) {
            if (!required.contains(name) && !optional.contains(name)) {
                throw invalid();
            }
        }
        for (String name : required) {
            if (!root.has(name)) {
                throw DocumentHubException.invalid(name);
            }
        }
        return new JsonInput(root);
    }

    public static Optional<UUID> uuid(String raw) {
        return raw != null && UUID_SHAPE.matcher(raw).matches() ? Optional.of(UUID.fromString(raw)) : Optional.empty();
    }

    public static CategoryId categoryId(String raw, String name) {
        if (raw == null) {
            return null;
        }
        return new CategoryId(uuid(raw).orElseThrow(() -> DocumentHubException.invalid(name)));
    }

    public boolean has(String name) {
        return root.has(name);
    }

    /** 안에 든 객체. 같은 규칙으로 검사한다. */
    public JsonInput object(String name, Set<String> required, Set<String> optional) {
        if (!root.has(name)) {
            throw DocumentHubException.invalid(name);
        }
        return checked(root.get(name), required, optional);
    }

    /** 보내지 않았으면 null이다. null을 직접 보낸 것은 다른 형식이라 거부한다. */
    public String text(String name) {
        JsonNode node = root.get(name);
        if (node == null) {
            return null;
        }
        if (!node.isString()) {
            throw DocumentHubException.invalid(name);
        }
        return node.stringValue();
    }

    public int integer(String name) {
        JsonNode node = root.get(name);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
            throw DocumentHubException.invalid(name);
        }
        return node.intValue();
    }

    public CategoryId categoryId(String name) {
        return categoryId(text(name), name);
    }

    private static DocumentHubException invalid() {
        return new DocumentHubException(DocumentHubErrorCode.INVALID_REQUEST);
    }

    @Override
    public String toString() {
        return "JsonInput[redacted]";
    }
}
