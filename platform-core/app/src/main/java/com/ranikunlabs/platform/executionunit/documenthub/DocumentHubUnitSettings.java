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
 * 기존 한도 값에는 코드 기본값이 없다. 빠진 값을 조용히 대신하지 않는다. 예외는 AI 고치기·지우기 한도 네 개뿐이며,
 * 비어 있으면 승인 상한(초기 정책 후보)을 쓴다(새 환경 변수 없이 기동하도록 한 설계 결정). 값이 있으면 같은 검사를 한다. 값은 1 이상이고 승인 상한
 * ({@link DocumentHubLimits#APPROVED_CEILING}, {@link RequestLimits#APPROVED_CEILING}) 이하여야 한다.
 *
 * @param table 문서 허브 DynamoDB 표 이름. 횟수 제한 항목도 같은 표에 둔다.
 * @param identityFunctionName Identity Lambda의 함수 이름. 별칭은 {@code document-hub}로 고정이며 설정으로 바꿀 수 없다.
 * @param allowedOrigins 웹 CORS 허용 출처. 정확히 일치하는 주소만 허용하고 비어 있으면 어떤 출처도 허용하지 않는다.
 * @param limits 저장 한도. 문서당 크기는 계정 용량을 넘을 수 없다.
 * @param requestLimits 요청 횟수 한도. 하루 한도는 분당 한도보다 작을 수 없다.
 * @param writesPaused 쓰기 일시 중단 여부. {@code enabled}면 false, {@code paused}면 true다.
 */
record DocumentHubUnitSettings(String table, String identityFunctionName, List<String> allowedOrigins,
                               DocumentHubLimits limits, RequestLimits requestLimits, boolean writesPaused) {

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
    /** 고치기·지우기 값은 선택이다. 없으면 승인 상한(초기 정책 후보)을 쓰고, 값이 있으면 형식과 범위를 검사한다. */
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
        return new DocumentHubUnitSettings(table, aliasMatch.group(1), origins(environment),
                limits(environment), requestLimits(environment), writesPaused(environment));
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

    private static RequestLimits requestLimits(Environment environment) {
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
        int aiUpdateMinute = (int) optionalBounded(environment, AI_UPDATES_PER_MINUTE_PROPERTY,
                AI_UPDATES_PER_MINUTE_ENV, ceiling.aiUpdatesPerMinute());
        int aiUpdateDay = (int) optionalBounded(environment, AI_UPDATES_PER_DAY_PROPERTY, AI_UPDATES_PER_DAY_ENV,
                ceiling.aiUpdatesPerDay());
        int aiDeleteMinute = (int) optionalBounded(environment, AI_DELETES_PER_MINUTE_PROPERTY,
                AI_DELETES_PER_MINUTE_ENV, ceiling.aiDeletesPerMinute());
        int aiDeleteDay = (int) optionalBounded(environment, AI_DELETES_PER_DAY_PROPERTY, AI_DELETES_PER_DAY_ENV,
                ceiling.aiDeletesPerDay());
        // 하루 한도가 분당 한도보다 작으면 두 구간의 뜻이 어긋난다.
        if (webDay < webMinute) {
            throw invalid(WEB_WRITES_PER_DAY_ENV);
        }
        if (aiDay < aiMinute) {
            throw invalid(AI_CREATES_PER_DAY_ENV);
        }
        if (aiUpdateDay < aiUpdateMinute) {
            throw invalid(AI_UPDATES_PER_DAY_ENV);
        }
        if (aiDeleteDay < aiDeleteMinute) {
            throw invalid(AI_DELETES_PER_DAY_ENV);
        }
        return new RequestLimits(reads, webMinute, webDay, aiMinute, aiDay, aiUpdateMinute, aiUpdateDay,
                aiDeleteMinute, aiDeleteDay);
    }

    /**
     * 선택 정수 설정. 없거나 빈 값이면 승인 상한을 쓴다(새 환경 변수 없이도 기동한다). 값이 있으면
     * {@link #bounded}와 같은 형식·범위 검사를 한다. 틀리면 기존 방식대로 기동을 멈춘다.
     */
    private static long optionalBounded(Environment environment, String property, String env, long ceiling) {
        if (environment.getProperty(property, "").isBlank()) {
            return ceiling;
        }
        return bounded(environment, property, env, ceiling);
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
