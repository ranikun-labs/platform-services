package com.ranikunlabs.platform.executionunit.documenthub;

import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/**
 * 문서 허브 실행 단위의 필수 설정. 값이 없거나, 형식이 틀리거나, 범위를 벗어나면 기동을 멈춘다(Fail Closed).
 *
 * <p>오류 메시지에는 설정 <b>이름</b>만 넣는다. 값은 넣지 않는다(주소·계정 값이 로그에 남지 않게 하기 위해서다).
 * 코드 기본값으로 빠진 값을 대신하지 않는다(2026-12-28 Owner 결정).
 *
 * <p>AI 고치기·지우기 한도 네 개({@code AI_UPDATES_*}, {@code AI_DELETES_*})는 <b>전부 없거나 전부 있어야 한다</b>.
 * 모두 없으면 서버는 기동하고 {@code document.update}·{@code document.delete}는 모르는 동작과 똑같이
 * {@code INVALID_REQUEST}로 거부한다(횟수를 세지 않고 기록도 쓰지 않는다). 일부만 있거나, 형식·범위가 틀리거나,
 * 하루 한도가 분당 한도보다 작으면 기동을 멈춘다. 모두 있고 맞으면 두 동작을 연다.
 * 값이 있을 때의 범위는 1 이상, 승인 상한({@link RequestLimits#APPROVED_CEILING}) 이하다.
 *
 * @param table 문서 허브 DynamoDB 표 이름. 횟수 제한 항목도 같은 표에 둔다.
 * @param identityFunctionName Identity Lambda의 함수 이름. 별칭은 {@code document-hub}로 고정이며 설정으로 바꿀 수 없다.
 * @param allowedOrigins 웹 CORS 허용 출처. 정확히 일치하는 주소만 허용하고 비어 있으면 어떤 출처도 허용하지 않는다.
 * @param limits 저장 한도. 문서당 크기는 계정 용량을 넘을 수 없다.
 * @param requestLimits 요청 횟수 한도. 하루 한도는 분당 한도보다 작을 수 없다.
 * @param writesPaused 쓰기 일시 중단 여부. {@code enabled}면 false, {@code paused}면 true다.
 * @param aiEditsEnabled AI 고치기·지우기 동작을 연다. 네 한도가 모두 있을 때만 true다.
 */
record DocumentHubUnitSettings(String table, String identityFunctionName, List<String> allowedOrigins,
                               DocumentHubLimits limits, RequestLimits requestLimits, boolean writesPaused,
                               boolean aiEditsEnabled) {

    static final String TABLE_ENV = "PLATFORM_DOCUMENT_HUB_TABLE";
    static final String IDENTITY_ALIAS_ARN_ENV = "PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN";
    static final String CORS_ORIGINS_ENV = "PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS";

    static final String TABLE_PROPERTY = "platform.document-hub.table";
    static final String IDENTITY_ALIAS_ARN_PROPERTY = "platform.document-hub.identity-alias-arn";
    static final String CORS_ORIGINS_PROPERTY = "platform.document-hub.cors.allowed-origins";

    static final String MAX_STORAGE_BYTES_ENV = "PLATFORM_DOCUMENT_HUB_MAX_STORAGE_BYTES";
    static final String MAX_CATEGORIES_ENV = "PLATFORM_DOCUMENT_HUB_MAX_CATEGORIES";
    static final String MAX_DOCUMENTS_ENV = "PLATFORM_DOCUMENT_HUB_MAX_DOCUMENTS";
    static final String MAX_CONTENT_BYTES_ENV = "PLATFORM_DOCUMENT_HUB_MAX_CONTENT_BYTES";
    static final String READS_PER_MINUTE_ENV = "PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE";
    static final String WEB_WRITES_PER_MINUTE_ENV = "PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_MINUTE";
    static final String WEB_WRITES_PER_DAY_ENV = "PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_DAY";
    static final String AI_CREATES_PER_MINUTE_ENV = "PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_MINUTE";
    static final String AI_CREATES_PER_DAY_ENV = "PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_DAY";
    /** 고치기·지우기 네 값은 전부 없거나 전부 있어야 한다({@link #aiEditsEnabled} 참고). */
    static final String AI_UPDATES_PER_MINUTE_ENV = "PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE";
    static final String AI_UPDATES_PER_DAY_ENV = "PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_DAY";
    static final String AI_DELETES_PER_MINUTE_ENV = "PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_MINUTE";
    static final String AI_DELETES_PER_DAY_ENV = "PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY";
    static final String WRITES_ENV = "PLATFORM_DOCUMENT_HUB_WRITES";
    static final String WRITES_PROPERTY = "platform.document-hub.writes";
    static final String WRITES_ENABLED = "enabled";
    static final String WRITES_PAUSED = "paused";

    static final String MAX_STORAGE_BYTES_PROPERTY = "platform.document-hub.limits.max-storage-bytes";
    static final String MAX_CATEGORIES_PROPERTY = "platform.document-hub.limits.max-categories";
    static final String MAX_DOCUMENTS_PROPERTY = "platform.document-hub.limits.max-documents";
    static final String MAX_CONTENT_BYTES_PROPERTY = "platform.document-hub.limits.max-content-bytes";
    static final String READS_PER_MINUTE_PROPERTY = "platform.document-hub.request-limits.reads-per-minute";
    static final String WEB_WRITES_PER_MINUTE_PROPERTY =
            "platform.document-hub.request-limits.web-writes-per-minute";
    static final String WEB_WRITES_PER_DAY_PROPERTY = "platform.document-hub.request-limits.web-writes-per-day";
    static final String AI_CREATES_PER_MINUTE_PROPERTY =
            "platform.document-hub.request-limits.ai-creates-per-minute";
    static final String AI_CREATES_PER_DAY_PROPERTY = "platform.document-hub.request-limits.ai-creates-per-day";
    static final String AI_UPDATES_PER_MINUTE_PROPERTY =
            "platform.document-hub.request-limits.ai-updates-per-minute";
    static final String AI_UPDATES_PER_DAY_PROPERTY = "platform.document-hub.request-limits.ai-updates-per-day";
    static final String AI_DELETES_PER_MINUTE_PROPERTY =
            "platform.document-hub.request-limits.ai-deletes-per-minute";
    static final String AI_DELETES_PER_DAY_PROPERTY = "platform.document-hub.request-limits.ai-deletes-per-day";

    /** Identity 쪽 {@code DocumentHubAccountCheck.ALIAS}와 같은 값. */
    static final String IDENTITY_ALIAS = "document-hub";

    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_.-]{3,255}");
    /** 별칭까지 맞아야 한다. 별칭 없는 ARN이나 다른 별칭은 여기서 거부한다. */
    private static final Pattern IDENTITY_ALIAS_ARN = Pattern.compile(
            "arn:aws[a-z-]*:lambda:[a-z0-9-]+:[0-9]{12}:function:([A-Za-z0-9_-]{1,64}):" + IDENTITY_ALIAS);
    /** 계약 §7: 정해진 웹 주소만. https의 호스트와 포트만 받는다. 와일드카드, 경로, 사용자 정보는 이 형식에 맞지 않는다. */
    private static final Pattern HTTPS_ORIGIN = Pattern.compile("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?");
    /** 양의 십진 정수만. 부호, 공백, 소수, 앞자리 0, 자릿수 12개 초과는 형식에서 거부한다. */
    private static final Pattern DECIMAL_INTEGER = Pattern.compile("[1-9][0-9]{0,11}");

    static DocumentHubUnitSettings from(Environment environment) {
        String table = required(environment, TABLE_PROPERTY, TABLE_ENV);
        if (!TABLE.matcher(table).matches()) {
            throw invalid(TABLE_ENV);
        }
        String alias = required(environment, IDENTITY_ALIAS_ARN_PROPERTY, IDENTITY_ALIAS_ARN_ENV);
        var aliasMatch = IDENTITY_ALIAS_ARN.matcher(alias);
        if (!aliasMatch.matches()) {
            throw invalid(IDENTITY_ALIAS_ARN_ENV);
        }
        boolean aiEdits = aiEditsEnabled(environment);
        return new DocumentHubUnitSettings(table, aliasMatch.group(1), origins(environment),
                limits(environment), requestLimits(environment, aiEdits), writesPaused(environment), aiEdits);
    }

    /**
     * AI 고치기·지우기 네 값의 전부-또는-없음 판정. 네 값이 모두 비어 있으면 false(동작 꺼짐, 기동은 한다).
     * 하나라도 있으면 네 값이 모두 있어야 한다. 형식·범위 검사는 {@link #requestLimits}에서 한다.
     */
    private static boolean aiEditsEnabled(Environment environment) {
        List<String> props = List.of(AI_UPDATES_PER_MINUTE_PROPERTY, AI_UPDATES_PER_DAY_PROPERTY,
                AI_DELETES_PER_MINUTE_PROPERTY, AI_DELETES_PER_DAY_PROPERTY);
        List<String> envs = List.of(AI_UPDATES_PER_MINUTE_ENV, AI_UPDATES_PER_DAY_ENV,
                AI_DELETES_PER_MINUTE_ENV, AI_DELETES_PER_DAY_ENV);
        int present = 0;
        for (String property : props) {
            if (!environment.getProperty(property, "").isBlank()) {
                present++;
            }
        }
        if (present == 0) {
            return false;
        }
        for (int i = 0; i < props.size(); i++) {
            if (environment.getProperty(props.get(i), "").isBlank()) {
                throw missing(envs.get(i));
            }
        }
        return true;
    }

    /** 정확히 enabled 또는 paused만 받는다. 대소문자가 다르거나 다른 값이면 기동을 멈춘다. */
    private static boolean writesPaused(Environment environment) {
        String raw = environment.getProperty(WRITES_PROPERTY, "");
        if (raw.isEmpty()) {
            throw missing(WRITES_ENV);
        }
        return switch (raw) {
            case WRITES_ENABLED -> false;
            case WRITES_PAUSED -> true;
            default -> throw invalid(WRITES_ENV);
        };
    }

    /** 허용 출처 하나가 정확한 주소인지 본다. 와일드카드와 경로는 형식에서 거부된다. */
    static boolean isExactOrigin(String origin) {
        return origin != null && HTTPS_ORIGIN.matcher(origin).matches() && URI.create(origin).getHost() != null;
    }

    private static DocumentHubLimits limits(Environment environment) {
        DocumentHubLimits ceiling = DocumentHubLimits.APPROVED_CEILING;
        long storage = bounded(environment, MAX_STORAGE_BYTES_PROPERTY, MAX_STORAGE_BYTES_ENV,
                ceiling.maxStorageBytes());
        int categories = (int) bounded(environment, MAX_CATEGORIES_PROPERTY, MAX_CATEGORIES_ENV,
                ceiling.maxCategories());
        int documents = (int) bounded(environment, MAX_DOCUMENTS_PROPERTY, MAX_DOCUMENTS_ENV,
                ceiling.maxDocuments());
        int content = (int) bounded(environment, MAX_CONTENT_BYTES_PROPERTY, MAX_CONTENT_BYTES_ENV,
                ceiling.maxContentBytes());
        // 문서 하나가 계정 용량보다 클 수는 없다.
        if (content > storage) {
            throw invalid(MAX_CONTENT_BYTES_ENV);
        }
        return new DocumentHubLimits(storage, categories, documents, content);
    }

    private static RequestLimits requestLimits(Environment environment, boolean aiEdits) {
        RequestLimits ceiling = RequestLimits.APPROVED_CEILING;
        int reads = (int) bounded(environment, READS_PER_MINUTE_PROPERTY, READS_PER_MINUTE_ENV,
                ceiling.readsPerMinute());
        int webMinute = (int) bounded(environment, WEB_WRITES_PER_MINUTE_PROPERTY, WEB_WRITES_PER_MINUTE_ENV,
                ceiling.webWritesPerMinute());
        int webDay = (int) bounded(environment, WEB_WRITES_PER_DAY_PROPERTY, WEB_WRITES_PER_DAY_ENV,
                ceiling.webWritesPerDay());
        int aiMinute = (int) bounded(environment, AI_CREATES_PER_MINUTE_PROPERTY, AI_CREATES_PER_MINUTE_ENV,
                ceiling.aiCreatesPerMinute());
        int aiDay = (int) bounded(environment, AI_CREATES_PER_DAY_PROPERTY, AI_CREATES_PER_DAY_ENV,
                ceiling.aiCreatesPerDay());
        // 꺼져 있으면 값은 쓰이지 않는다. 승인 상한은 자리만 채우고, 라우팅이 두 동작을 막는다.
        int aiUpdateMinute = aiEdits
                ? (int) bounded(environment, AI_UPDATES_PER_MINUTE_PROPERTY, AI_UPDATES_PER_MINUTE_ENV,
                ceiling.aiUpdatesPerMinute())
                : (int) ceiling.aiUpdatesPerMinute();
        int aiUpdateDay = aiEdits
                ? (int) bounded(environment, AI_UPDATES_PER_DAY_PROPERTY, AI_UPDATES_PER_DAY_ENV,
                ceiling.aiUpdatesPerDay())
                : (int) ceiling.aiUpdatesPerDay();
        int aiDeleteMinute = aiEdits
                ? (int) bounded(environment, AI_DELETES_PER_MINUTE_PROPERTY, AI_DELETES_PER_MINUTE_ENV,
                ceiling.aiDeletesPerMinute())
                : (int) ceiling.aiDeletesPerMinute();
        int aiDeleteDay = aiEdits
                ? (int) bounded(environment, AI_DELETES_PER_DAY_PROPERTY, AI_DELETES_PER_DAY_ENV,
                ceiling.aiDeletesPerDay())
                : (int) ceiling.aiDeletesPerDay();
        // 하루 한도가 분당 한도보다 작으면 두 구간의 뜻이 어긋난다.
        if (webDay < webMinute) {
            throw invalid(WEB_WRITES_PER_DAY_ENV);
        }
        if (aiDay < aiMinute) {
            throw invalid(AI_CREATES_PER_DAY_ENV);
        }
        if (aiEdits && aiUpdateDay < aiUpdateMinute) {
            throw invalid(AI_UPDATES_PER_DAY_ENV);
        }
        if (aiEdits && aiDeleteDay < aiDeleteMinute) {
            throw invalid(AI_DELETES_PER_DAY_ENV);
        }
        return new RequestLimits(reads, webMinute, webDay, aiMinute, aiDay, aiUpdateMinute, aiUpdateDay,
                aiDeleteMinute, aiDeleteDay);
    }

    /** 필수 정수 설정. 없거나 빈 값이면 필수 오류, 형식이 틀리거나 1~승인 상한 밖이면 형식 오류다. */
    private static long bounded(Environment environment, String property, String env, long ceiling) {
        String raw = environment.getProperty(property, "");
        if (raw.isBlank()) {
            throw missing(env);
        }
        if (!DECIMAL_INTEGER.matcher(raw).matches()) {
            throw invalid(env);
        }
        long value = Long.parseLong(raw);
        if (value < 1 || value > ceiling) {
            throw invalid(env);
        }
        return value;
    }

    private static List<String> origins(Environment environment) {
        String raw = environment.getProperty(CORS_ORIGINS_PROPERTY, "");
        List<String> origins = new ArrayList<>();
        for (String item : raw.split(",")) {
            String origin = item.strip();
            if (origin.isEmpty()) {
                continue;
            }
            if (!isExactOrigin(origin)) {
                throw invalid(CORS_ORIGINS_ENV);
            }
            origins.add(origin);
        }
        return List.copyOf(origins);
    }

    private static String required(Environment environment, String property, String env) {
        String value = environment.getProperty(property, "").strip();
        if (value.isEmpty()) {
            throw missing(env);
        }
        return value;
    }

    private static IllegalStateException missing(String env) {
        return new IllegalStateException("Document hub unit setting is required: " + env);
    }

    private static IllegalStateException invalid(String env) {
        return new IllegalStateException("Document hub unit setting has an invalid form: " + env);
    }
}
