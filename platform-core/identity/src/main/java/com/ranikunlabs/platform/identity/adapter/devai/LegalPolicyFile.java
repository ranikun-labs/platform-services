package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.core.TermsCatalog.LegalDocument;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 법률 목록 파일 {@code dev-ai-auth/legal-policy.json}의 형식 해석(RPL-393). 모양만 본다: 최상위는 {@code documents} 하나,
 * 문서는 정해진 다섯 필드만 가진다. 버전·해시·순서·중복 검사는 {@link com.ranikunlabs.platform.identity.core.TermsCatalog}가 한다.
 * 형식이 틀리면 기동을 거부한다(IllegalStateException).
 */
public final class LegalPolicyFile {

    /** 클래스패스 위치. 값은 시행 전에 웹 문서 해시와 함께 PR로 넣는다. */
    public static final String RESOURCE = "/dev-ai-auth/legal-policy.json";

    private static final Set<String> DOCUMENT_FIELDS = Set.of("type", "version", "effectiveAt", "reagree", "sha256");
    private static final ObjectMapper JSON = new ObjectMapper();

    private LegalPolicyFile() {
    }

    /** 리소스를 읽어 해석한다. 파일이 없거나 읽을 수 없으면 기동을 거부한다. */
    public static List<LegalDocument> readResource() {
        try (InputStream in = LegalPolicyFile.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw invalid(RESOURCE + " is missing");
            }
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException readFailure) {
            throw invalid(RESOURCE + " cannot be read");
        }
    }

    /** 문자열 형식을 해석한다. 시험과 리소스 읽기가 같은 규칙을 쓴다. */
    public static List<LegalDocument> parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json == null ? "" : json);
        } catch (RuntimeException notJson) {
            throw invalid("legal policy file is not valid JSON");
        }
        if (root == null || !root.isObject() || count(root) != 1 || root.get("documents") == null
                || !root.get("documents").isArray()) {
            throw invalid("legal policy file must be an object with only a documents array");
        }
        List<LegalDocument> out = new ArrayList<>();
        for (JsonNode doc : root.get("documents")) {
            if (!doc.isObject()) {
                throw invalid("each legal document must be an object");
            }
            Set<String> names = new HashSet<>();
            doc.propertyNames().forEach(names::add);
            if (!names.equals(DOCUMENT_FIELDS)) {
                throw invalid("each legal document must have exactly type, version, effectiveAt, reagree, sha256");
            }
            JsonNode reagree = doc.get("reagree");
            if (reagree == null || !reagree.isBoolean()) {
                throw invalid("a legal document reagree must be true or false");
            }
            out.add(new LegalDocument(text(doc, "type"), text(doc, "version"), instant(text(doc, "effectiveAt")),
                    reagree.booleanValue(), text(doc, "sha256")));
        }
        return List.copyOf(out);
    }

    private static int count(JsonNode node) {
        int n = 0;
        for (String ignored : node.propertyNames()) {
            n++;
        }
        return n;
    }

    /** 문자열이 아니면 null이다. 그 뒤 검사가 null을 형식 위반으로 거른다. */
    private static String text(JsonNode doc, String field) {
        JsonNode value = doc.get(field);
        return value == null || !value.isString() ? null : value.asString();
    }

    private static java.time.Instant instant(String text) {
        if (text == null) {
            throw invalid("a legal document effectiveAt must be a string with an offset");
        }
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException badTime) {
            throw invalid("a legal document effectiveAt is not an ISO date-time with an offset");
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("platform.identity.dev-ai-auth: " + message);
    }
}
