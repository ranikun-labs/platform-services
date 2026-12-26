package com.ranikunlabs.platform.executionunit.documenthub;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;

/**
 * 문서 허브 실행 단위의 필수·선택 설정. 값이 없거나 형식이 틀리면 기동을 멈춘다.
 *
 * <p>오류 메시지에는 설정 <b>이름</b>만 넣는다. 값은 넣지 않는다(주소·계정 값이 로그에 남지 않게 하기 위해서다).
 *
 * @param table 문서 허브 DynamoDB 표 이름. 횟수 제한 항목도 같은 표에 둔다.
 * @param identityFunctionName Identity Lambda의 함수 이름. 별칭은 {@code document-hub}로 고정이며 설정으로 바꿀 수 없다.
 * @param allowedOrigins 웹 CORS 허용 출처. 정확히 일치하는 주소만 허용하고 비어 있으면 어떤 출처도 허용하지 않는다.
 */
record DocumentHubUnitSettings(String table, String identityFunctionName, List<String> allowedOrigins) {

    static final String TABLE_ENV = "PLATFORM_DOCUMENT_HUB_TABLE";
    static final String IDENTITY_ALIAS_ARN_ENV = "PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN";
    static final String CORS_ORIGINS_ENV = "PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS";

    static final String TABLE_PROPERTY = "platform.document-hub.table";
    static final String IDENTITY_ALIAS_ARN_PROPERTY = "platform.document-hub.identity-alias-arn";
    static final String CORS_ORIGINS_PROPERTY = "platform.document-hub.cors.allowed-origins";

    /** Identity 쪽 {@code DocumentHubAccountCheck.ALIAS}와 같은 값. */
    static final String IDENTITY_ALIAS = "document-hub";

    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_.-]{3,255}");
    /** 별칭까지 맞아야 한다. 별칭 없는 ARN이나 다른 별칭은 여기서 거부한다. */
    private static final Pattern IDENTITY_ALIAS_ARN = Pattern.compile(
            "arn:aws[a-z-]*:lambda:[a-z0-9-]+:[0-9]{12}:function:([A-Za-z0-9_-]{1,64}):" + IDENTITY_ALIAS);
    private static final Pattern HTTPS_ORIGIN = Pattern.compile("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?");
    private static final Pattern LOCAL_ORIGIN = Pattern.compile("http://localhost(:[0-9]{1,5})?");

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
        return new DocumentHubUnitSettings(table, aliasMatch.group(1), origins(environment));
    }

    /** 허용 출처 하나가 정확한 주소인지 본다. 와일드카드와 경로는 형식에서 거부된다. */
    static boolean isExactOrigin(String origin) {
        return origin != null && (HTTPS_ORIGIN.matcher(origin).matches() || LOCAL_ORIGIN.matcher(origin).matches())
                && URI.create(origin).getHost() != null;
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
            throw new IllegalStateException("Document hub unit setting is required: " + env);
        }
        return value;
    }

    private static IllegalStateException invalid(String env) {
        return new IllegalStateException("Document hub unit setting has an invalid form: " + env);
    }
}
