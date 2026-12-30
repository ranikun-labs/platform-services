package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.DevAiScope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * G5 고정 client 표의 파일 방식(RPL-393). 파일 {@code dev-ai-auth/consent-clients.json}은 설정
 * {@code platform.identity.dev-ai.consent-clients-source=file}일 때만 기동 시 한 번 읽는다. 요청 처리 중에는 읽지 않는다.
 *
 * <p>모양: 최상위는 {@code clients} 배열 하나, 항목은 {@code clientId·name·scopesCap} 세 필드만 가진다. 빈 배열은 거부한다.
 * 권한 이름은 {@link #KNOWN_SCOPES}에 있는 것만 받고, 정규 형태가 아니면 거부한다. 형식이 틀리면 기동을 거부한다(IllegalStateException).
 * 파일 경로에 {@code auth}가 들어가므로 이 파일을 바꾸는 PR은 병합 때 Owner 확인 대상이다.
 */
final class DevAiConsentClientsFile {

    /** 클래스패스 위치. 값은 계약 승인 뒤 파일 PR로만 바꾼다. */
    static final String RESOURCE = "/dev-ai-auth/consent-clients.json";

    /** 코드가 아는 권한 이름(계약 DEC-161, DEC-177). 새 이름은 계약 승인 뒤 이 목록과 시험을 함께 바꾼다. */
    static final Set<String> KNOWN_SCOPES = Set.of("mcp:read");

    private static final Set<String> TOP_FIELDS = Set.of("clients");
    private static final Set<String> CLIENT_FIELDS = Set.of("clientId", "name", "scopesCap");
    private static final ObjectMapper JSON = new ObjectMapper();

    private DevAiConsentClientsFile() {
    }

    /** 클래스패스 리소스를 문자열로 읽는다. 없거나 읽을 수 없으면 기동을 거부한다. */
    static String load(String resource) {
        try (InputStream in = DevAiConsentClientsFile.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw invalid(resource + " is missing");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException readFailure) {
            throw invalid(resource + " cannot be read");
        }
    }

    /** 파일 내용을 해석한다. 모양·clientId 형식·이름·권한 이름·정규 형태·중복을 검사한다. */
    static List<DevAiConsentClients.Entry> parse(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json == null ? "" : json);
        } catch (RuntimeException notJson) {
            throw invalid("consent client file is not valid JSON");
        }
        if (root == null || !root.isObject() || !fieldNames(root).equals(TOP_FIELDS) || !root.get("clients").isArray()) {
            throw invalid("consent client file must be an object with only a clients array");
        }
        JsonNode clients = root.get("clients");
        if (clients.size() == 0) {
            throw invalid("consent client file must list at least one client");
        }
        List<DevAiConsentClients.Entry> out = new ArrayList<>();
        for (JsonNode item : clients) {
            if (!item.isObject() || !fieldNames(item).equals(CLIENT_FIELDS)) {
                throw invalid("each client must have exactly clientId, name, scopesCap");
            }
            String clientId = text(item, "clientId");
            if (clientId == null || !DevAiConsentClients.CLIENT_ID.matcher(clientId).matches()) {
                throw invalid("a client clientId has an invalid format");
            }
            String name = text(item, "name");
            if (name == null || name.isBlank()) {
                throw invalid("a client name must be a non-empty string");
            }
            String scopesCap = text(item, "scopesCap");
            checkScopes(scopesCap);
            out.add(new DevAiConsentClients.Entry(clientId, name, scopesCap));
        }
        return List.copyOf(out);
    }

    /** 정규 형태이고 모든 토큰이 코드가 아는 권한 이름이어야 한다. 모르는 이름은 값을 싣지 않고 거부한다. */
    private static void checkScopes(String scopesCap) {
        if (scopesCap == null || !DevAiScope.isCanonical(scopesCap)) {
            throw invalid("a client scopesCap must be a non-empty canonical scope string");
        }
        for (String token : scopesCap.split(" ")) {
            if (!KNOWN_SCOPES.contains(token)) {
                throw invalid("a client scopesCap uses a permission name the code does not know");
            }
        }
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    /** 문자열이 아니면 null이다. 호출한 쪽이 null을 형식 위반으로 거른다. */
    private static String text(JsonNode item, String field) {
        JsonNode value = item.get(field);
        return value == null || !value.isString() ? null : value.asString();
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("platform.identity.dev-ai.consent-clients: " + message);
    }
}
