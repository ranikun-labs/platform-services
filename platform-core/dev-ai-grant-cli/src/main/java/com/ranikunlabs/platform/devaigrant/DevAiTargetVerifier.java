package com.ranikunlabs.platform.devaigrant;

import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that the Aurora and DynamoDB settings the process is about to use point at the trusted DEV target. This
 * is the check that stops a run whose {@code PLATFORM_ENVIRONMENT=dev} label is true only on paper.
 *
 * <p>It is a pure function of the effective property values, so it can run before the Spring context connects to
 * anything. The values are compared exactly. The Aurora URL must be a single-host PostgreSQL URL, and its only
 * allowed query keys are TLS options. Any other key, such as {@code host} or {@code user}, could move the connection,
 * so it is refused. Error messages name the field and never print the configured value.
 */
final class DevAiTargetVerifier {

    static final String KEY_DATASOURCE_URL = "platform.identity.datasource.url";
    static final String KEY_REGION = "platform.identity.account-status.region";
    static final String KEY_ACCOUNT_STATUS_TABLE = "platform.identity.account-status.account-status-table";
    static final String KEY_HANDOFF_TABLE = "platform.identity.account-status.handoff-table";
    static final String KEY_ENDPOINT_OVERRIDE = "platform.identity.account-status.endpoint-override";
    static final String KEY_IDENTITY_TABLE = "platform.identity.dev-ai-auth.identity-table";
    static final String KEY_STORE = "platform.identity.store";
    static final String KEY_LEDGER_OPT_IN = "platform.identity.dev-ai-grant.dynamodb-ledger";

    private static final Pattern POSTGRES_URL = Pattern.compile(
            "jdbc:postgresql://([A-Za-z0-9.-]+)(?::(\\d{1,5}))?/([A-Za-z0-9_-]+)(?:\\?([A-Za-z0-9_=&./%-]*))?");
    private static final Set<String> ALLOWED_QUERY_KEYS = Set.of("sslmode", "sslrootcert");

    private DevAiTargetVerifier() {
    }

    /**
     * @param properties the effective value of a property (for example {@code Environment::getProperty})
     * @throws TargetMismatchException when a value differs from the trusted DEV target
     */
    static void verify(TrustedDevTarget target, Function<String, String> properties) {
        verify(target, properties, StoreMode.JPA);
    }

    /**
     * DynamoDB mode checks the store property and the DynamoDB target only. The Aurora URL is not used and not checked.
     * If the store property were {@code jpa} here, the Aurora ledger would be used, so it is refused.
     */
    static void verify(TrustedDevTarget target, Function<String, String> properties, StoreMode mode) {
        // Both modes check the effective values, not the defaults this CLI passes. A default property has the lowest
        // precedence, so an environment variable or SPRING_APPLICATION_JSON can override it. The store must equal the
        // selected mode, and the DynamoDB ledger opt-in is the only switch that opens the operator ledger.
        if (!mode.value().equals(properties.apply(KEY_STORE))) {
            throw new TargetMismatchException("저장소 설정이 선택한 모드와 다르다고 확인되어 거부합니다.");
        }
        String ledgerOptIn = properties.apply(KEY_LEDGER_OPT_IN);
        if (mode == StoreMode.DYNAMODB) {
            if (!"true".equals(ledgerOptIn)) {
                throw new TargetMismatchException("DynamoDB 원장 opt-in이 정확히 true가 아니라서 거부합니다.");
            }
            verifyDynamo(target, properties);
            if (target.identityTable() == null || !target.identityTable().equals(properties.apply(KEY_IDENTITY_TABLE))) {
                throw new TargetMismatchException("identity 테이블 이름이 DEV 대상과 다르다고 확인되어 거부합니다.");
            }
            return;
        }
        // JPA mode never opens the DynamoDB ledger. Any opt-in value, even "false", is refused (fail-closed).
        if (ledgerOptIn != null) {
            throw new TargetMismatchException("JPA 모드에서 DynamoDB 원장 opt-in이 설정되어 거부합니다.");
        }
        verifyAurora(target, properties.apply(KEY_DATASOURCE_URL));
        verifyDynamo(target, properties);
    }

    private static void verifyAurora(TrustedDevTarget target, String url) {
        if (url == null || url.isBlank()) {
            throw new TargetMismatchException("Aurora 접속 URL(" + KEY_DATASOURCE_URL + ")이 없어 거부합니다.");
        }
        Matcher matcher = POSTGRES_URL.matcher(url.trim());
        if (!matcher.matches()) {
            throw new TargetMismatchException(
                    "Aurora 접속 URL 형식이 허용 형식(단일 호스트 jdbc:postgresql)과 달라 거부합니다.");
        }
        if (!target.auroraHost().equalsIgnoreCase(matcher.group(1))) {
            throw new TargetMismatchException("Aurora 호스트가 DEV 대상과 다르다고 확인되어 거부합니다.");
        }
        if (!target.auroraDatabase().equals(matcher.group(3))) {
            throw new TargetMismatchException("Aurora 데이터베이스 이름이 DEV 대상과 다르다고 확인되어 거부합니다.");
        }
        String query = matcher.group(4);
        if (query != null && !query.isEmpty()) {
            for (String pair : query.split("&", -1)) {
                String key = pair.split("=", 2)[0];
                if (!ALLOWED_QUERY_KEYS.contains(key)) {
                    throw new TargetMismatchException("Aurora 접속 URL의 옵션이 허용 목록에 없어 거부합니다.");
                }
            }
        }
    }

    private static void verifyDynamo(TrustedDevTarget target, Function<String, String> properties) {
        // Exact match only. A missing or blank value would let the identity module skip the override and use the
        // shared config file endpoint_url, so the pinned official URI is the only accepted value (PS100-R3-M01).
        String endpointOverride = properties.apply(KEY_ENDPOINT_OVERRIDE);
        if (!TrustedAwsEndpoints.DYNAMODB.toString().equals(endpointOverride)) {
            throw new TargetMismatchException("DynamoDB 엔드포인트가 고정 값과 다르다고 확인되어 거부합니다.");
        }
        if (!target.region().equals(properties.apply(KEY_REGION))) {
            throw new TargetMismatchException("DynamoDB 리전이 DEV 대상과 다르다고 확인되어 거부합니다.");
        }
        if (!target.accountStatusTable().equals(properties.apply(KEY_ACCOUNT_STATUS_TABLE))) {
            throw new TargetMismatchException("사본 테이블 이름이 DEV 대상과 다르다고 확인되어 거부합니다.");
        }
        if (!target.handoffTable().equals(properties.apply(KEY_HANDOFF_TABLE))) {
            throw new TargetMismatchException("핸드오프 테이블 이름이 DEV 대상과 다르다고 확인되어 거부합니다.");
        }
    }
}
