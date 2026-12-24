package com.ranikunlabs.platform.documenthub.adapter.http;

import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 요청에서 정해진 입력만 꺼낸다. 모르는 항목, 두 번 보낸 항목, 다른 형식은 모두 거부한다.
 * 오류에는 계약에 있는 항목 이름만 적는다. 모르는 항목의 이름은 사용자가 보낸 값이라 적지 않는다.
 */
final class RequestInput {

    /** JSON에서 한 글자가 최대 6배로 늘 수 있어, 허용하는 본문 100KiB보다 크게 잡는다. */
    static final int MAX_BODY_BYTES = 640 * 1024;

    /** 앱 설정이 바뀌어도 엄격함이 달라지지 않도록 전용으로 둔다. */
    private static final JsonMapper STRICT_JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    /** {@code UUID.fromString}은 "1-1-1-1-1"도 받는다. */
    private static final Pattern UUID_SHAPE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern DIGITS = Pattern.compile("[0-9]{1,9}");

    private RequestInput() {
    }

    /** 헤더가 정확히 하나일 때만 값을 준다. 여러 개면 어느 것이 맞는지 고르지 않는다. */
    static String singleHeader(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        return values.size() == 1 ? values.getFirst() : null;
    }

    static Optional<UUID> uuid(String raw) {
        return raw != null && UUID_SHAPE.matcher(raw).matches() ? Optional.of(UUID.fromString(raw)) : Optional.empty();
    }

    /** 본문이 없는 요청의 주소 항목. */
    static Query query(HttpServletRequest request, Set<String> allowed) {
        if (request.getContentLengthLong() > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null) {
            throw invalid();
        }
        return readQuery(request, allowed);
    }

    /**
     * JSON 객체 본문.
     *
     * @param whenTooLarge 읽을 수 있는 크기를 넘었을 때의 오류. 끝까지 읽지 않고 거부한다.
     */
    static Body body(HttpServletRequest request, Set<String> required, Set<String> optional,
                     DocumentHubException whenTooLarge) {
        // 형식을 먼저 확인한다. 폼 형식이면 주소 항목을 읽을 때 서블릿이 본문까지 읽는다.
        requireJson(request);
        readQuery(request, Set.of());
        JsonNode root = parse(readLimited(request, whenTooLarge));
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
        return new Body(root);
    }

    static DocumentHubException invalid() {
        return new DocumentHubException(DocumentHubErrorCode.INVALID_REQUEST);
    }

    private static Query readQuery(HttpServletRequest request, Set<String> allowed) {
        Map<String, String[]> parameters;
        try {
            parameters = request.getParameterMap();
        } catch (IllegalStateException exception) {
            // Tomcat은 잘못된 퍼센트 인코딩을 이렇게 알린다.
            throw invalid();
        }
        parameters.forEach((name, values) -> {
            if (!allowed.contains(name)) {
                throw invalid();
            }
            if (values.length != 1) {
                throw DocumentHubException.invalid(name);
            }
        });
        return new Query(parameters);
    }

    private static void requireJson(HttpServletRequest request) {
        try {
            String contentType = request.getContentType();
            if (contentType == null || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType))) {
                throw invalid();
            }
        } catch (InvalidMediaTypeException exception) {
            throw invalid();
        }
    }

    private static byte[] readLimited(HttpServletRequest request, DocumentHubException whenTooLarge) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw whenTooLarge;
        }
        try {
            // 길이를 알리지 않고 나눠 보내는 요청도 한도에서 끊는다.
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw whenTooLarge;
            }
            return bytes;
        } catch (IOException exception) {
            throw invalid();
        }
    }

    private static JsonNode parse(byte[] bytes) {
        try {
            return STRICT_JSON.readTree(bytes);
        } catch (JacksonException exception) {
            // 원인 메시지에는 본문 일부가 들어 있어 이어 붙이지 않는다.
            throw invalid();
        }
    }

    private static CategoryId toCategoryId(String raw, String name) {
        if (raw == null) {
            return null;
        }
        return new CategoryId(uuid(raw).orElseThrow(() -> DocumentHubException.invalid(name)));
    }

    /** 보내지 않은 항목은 null이다. */
    record Query(Map<String, String[]> parameters) {

        String text(String name) {
            String[] values = parameters.get(name);
            return values == null ? null : values[0];
        }

        Integer integer(String name) {
            String raw = text(name);
            if (raw == null) {
                return null;
            }
            if (!DIGITS.matcher(raw).matches()) {
                throw DocumentHubException.invalid(name);
            }
            return Integer.valueOf(raw);
        }

        int requiredInteger(String name) {
            Integer value = integer(name);
            if (value == null) {
                throw DocumentHubException.invalid(name);
            }
            return value;
        }

        CategoryId categoryId(String name) {
            return toCategoryId(text(name), name);
        }

        @Override
        public String toString() {
            return "Query[redacted]";
        }
    }

    record Body(JsonNode root) {

        boolean has(String name) {
            return root.has(name);
        }

        /** 보내지 않았으면 null이다. null을 직접 보낸 것은 다른 형식이라 거부한다. */
        String text(String name) {
            JsonNode node = root.get(name);
            if (node == null) {
                return null;
            }
            if (!node.isString()) {
                throw DocumentHubException.invalid(name);
            }
            return node.stringValue();
        }

        int integer(String name) {
            JsonNode node = root.get(name);
            if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
                throw DocumentHubException.invalid(name);
            }
            return node.intValue();
        }

        CategoryId categoryId(String name) {
            return toCategoryId(text(name), name);
        }

        @Override
        public String toString() {
            return "Body[redacted]";
        }
    }
}
