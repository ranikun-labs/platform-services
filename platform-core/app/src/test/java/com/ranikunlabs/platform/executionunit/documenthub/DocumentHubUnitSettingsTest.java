package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class DocumentHubUnitSettingsTest {

    private static final String ALIAS_ARN =
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:document-hub";

    /** 설정 이름과 속성 이름, 승인값을 짝지은 표. 한 줄마다 한 규칙을 본다. */
    private static final Map<String, String> LIMIT_PROPERTIES = Map.ofEntries(
            Map.entry(DocumentHubUnitSettings.MAX_STORAGE_BYTES_PROPERTY, "10485760"),
            Map.entry(DocumentHubUnitSettings.MAX_CATEGORIES_PROPERTY, "30"),
            Map.entry(DocumentHubUnitSettings.MAX_DOCUMENTS_PROPERTY, "200"),
            Map.entry(DocumentHubUnitSettings.MAX_CONTENT_BYTES_PROPERTY, "102400"),
            Map.entry(DocumentHubUnitSettings.READS_PER_MINUTE_PROPERTY, "60"),
            Map.entry(DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_PROPERTY, "20"),
            Map.entry(DocumentHubUnitSettings.WEB_WRITES_PER_DAY_PROPERTY, "500"),
            Map.entry(DocumentHubUnitSettings.AI_CREATES_PER_MINUTE_PROPERTY, "10"),
            Map.entry(DocumentHubUnitSettings.AI_CREATES_PER_DAY_PROPERTY, "100"),
            Map.entry(DocumentHubUnitSettings.WRITES_PROPERTY, "enabled"));

    /** AI 고치기·지우기 네 값의 승인값. 네 값은 전부 있거나 전부 없어야 한다. */
    private static final Map<String, String> EDIT_PROPERTIES = Map.of(
            DocumentHubUnitSettings.AI_UPDATES_PER_MINUTE_PROPERTY, "10",
            DocumentHubUnitSettings.AI_UPDATES_PER_DAY_PROPERTY, "100",
            DocumentHubUnitSettings.AI_DELETES_PER_MINUTE_PROPERTY, "5",
            DocumentHubUnitSettings.AI_DELETES_PER_DAY_PROPERTY, "20");

    private static Map<String, String> withEdits(Map<String, String> base) {
        var merged = new java.util.HashMap<>(base);
        merged.putAll(EDIT_PROPERTIES);
        return merged;
    }

    /** 쓰기 중단 설정. 값이 없거나 정해진 두 값이 아니면 이름만 알리며 멈춘다. */
    @Test
    void writesAcceptsOnlyEnabledOrPausedExactly() {
        var paused = new java.util.HashMap<>(LIMIT_PROPERTIES);
        paused.put(DocumentHubUnitSettings.WRITES_PROPERTY, "paused");
        assertThat(DocumentHubUnitSettings.from(env(paused)).writesPaused()).isTrue();

        var enabled = new java.util.HashMap<>(LIMIT_PROPERTIES);
        enabled.put(DocumentHubUnitSettings.WRITES_PROPERTY, "enabled");
        assertThat(DocumentHubUnitSettings.from(env(enabled)).writesPaused()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Paused", "PAUSED", "Enabled", " paused", "paused ", "on", "true", "off"})
    void aMissingOrOtherWritesValueFailsStartupAndNamesOnlyTheVariable(String raw) {
        var properties = new java.util.HashMap<>(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.WRITES_PROPERTY, raw);
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_WRITES")
                .hasMessageNotContaining("PAUSED");
    }

    private static final Map<String, String> ENV_OF_PROPERTY = Map.ofEntries(
            Map.entry(DocumentHubUnitSettings.MAX_STORAGE_BYTES_PROPERTY,
                    DocumentHubUnitSettings.MAX_STORAGE_BYTES_ENV),
            Map.entry(DocumentHubUnitSettings.MAX_CATEGORIES_PROPERTY, DocumentHubUnitSettings.MAX_CATEGORIES_ENV),
            Map.entry(DocumentHubUnitSettings.MAX_DOCUMENTS_PROPERTY, DocumentHubUnitSettings.MAX_DOCUMENTS_ENV),
            Map.entry(DocumentHubUnitSettings.MAX_CONTENT_BYTES_PROPERTY,
                    DocumentHubUnitSettings.MAX_CONTENT_BYTES_ENV),
            Map.entry(DocumentHubUnitSettings.READS_PER_MINUTE_PROPERTY, DocumentHubUnitSettings.READS_PER_MINUTE_ENV),
            Map.entry(DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_PROPERTY,
                    DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_ENV),
            Map.entry(DocumentHubUnitSettings.WEB_WRITES_PER_DAY_PROPERTY,
                    DocumentHubUnitSettings.WEB_WRITES_PER_DAY_ENV),
            Map.entry(DocumentHubUnitSettings.AI_CREATES_PER_MINUTE_PROPERTY,
                    DocumentHubUnitSettings.AI_CREATES_PER_MINUTE_ENV),
            Map.entry(DocumentHubUnitSettings.AI_CREATES_PER_DAY_PROPERTY,
                    DocumentHubUnitSettings.AI_CREATES_PER_DAY_ENV));

    @Test
    void approvedValuesStartAndBecomeTheLimitsExactly() {
        var settings = DocumentHubUnitSettings.from(env(withEdits(LIMIT_PROPERTIES)));

        assertThat(settings.aiEditsEnabled()).isTrue();
        assertThat(settings.table()).isEqualTo("test-document-hub");
        assertThat(settings.identityFunctionName()).isEqualTo("ranikun-platform-dev-identity");
        assertThat(settings.allowedOrigins()).isEmpty();
        assertThat(settings.limits()).isEqualTo(new DocumentHubLimits(10_485_760L, 30, 200, 102_400));
        assertThat(settings.requestLimits()).isEqualTo(new RequestLimits(60, 20, 500, 10, 100, 10, 100, 5, 20));
    }

    /** 조합 1: 네 값이 모두 없으면 기동하고 고치기·지우기는 꺼진다. 한도 값은 쓰이지 않는다. */
    @Test
    void allFourEditLimitsAbsentStartsWithEditsDisabled() {
        var settings = DocumentHubUnitSettings.from(env(LIMIT_PROPERTIES));

        assertThat(settings.aiEditsEnabled()).isFalse();
        assertThat(settings.requestLimits().aiCreatesPerDay()).isEqualTo(100);
    }

    /** 조합 2: 네 값 중 하나라도 없거나 비어 있으면 그 변수 이름만 알리며 기동을 멈춘다. */
    @ParameterizedTest
    @CsvSource({
            "platform.document-hub.request-limits.ai-updates-per-minute,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-day,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_DAY",
            "platform.document-hub.request-limits.ai-deletes-per-minute,PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-deletes-per-day,PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY"})
    void aSinglyMissingEditLimitFailsStartupAndNamesOnlyTheVariable(String property, String env) {
        var missing = withEdits(LIMIT_PROPERTIES);
        missing.remove(property);
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(missing)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Document hub unit setting is required: " + env);

        var blank = withEdits(LIMIT_PROPERTIES);
        blank.put(property, "  ");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(blank)))
                .hasMessage("Document hub unit setting is required: " + env);
    }

    /** 조합 3: 네 값이 모두 맞으면 두 동작이 켜지고, 값이 그대로 한도가 된다. 낮은 값도 승인 상한 안이면 받는다. */
    @Test
    void allFourEditLimitsValidEnableEditsWithTheirValues() {
        var properties = withEdits(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.AI_UPDATES_PER_MINUTE_PROPERTY, "3");
        properties.put(DocumentHubUnitSettings.AI_UPDATES_PER_DAY_PROPERTY, "30");
        properties.put(DocumentHubUnitSettings.AI_DELETES_PER_MINUTE_PROPERTY, "1");
        properties.put(DocumentHubUnitSettings.AI_DELETES_PER_DAY_PROPERTY, "1");

        var settings = DocumentHubUnitSettings.from(env(properties));

        assertThat(settings.aiEditsEnabled()).isTrue();
        assertThat(settings.requestLimits().aiUpdatesPerMinute()).isEqualTo(3);
        assertThat(settings.requestLimits().aiUpdatesPerDay()).isEqualTo(30);
        assertThat(settings.requestLimits().aiDeletesPerMinute()).isEqualTo(1);
        assertThat(settings.requestLimits().aiDeletesPerDay()).isEqualTo(1);
    }

    /** 조합 4: 네 값이 모두 있어도 형식·범위·하루 값이 틀리면 기동을 멈춘다. */
    @ParameterizedTest
    @CsvSource({
            "platform.document-hub.request-limits.ai-updates-per-minute,0,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-minute,11,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-minute,+5,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-minute,05,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-minute,1.5,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-minute,x,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-updates-per-day,101,PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_DAY",
            "platform.document-hub.request-limits.ai-deletes-per-minute,6,PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_MINUTE",
            "platform.document-hub.request-limits.ai-deletes-per-day,21,PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY"})
    void aPresentButWrongEditLimitFailsStartupAndNeverEchoesTheValue(String property, String raw, String env) {
        var properties = withEdits(LIMIT_PROPERTIES);
        properties.put(property, raw);
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Document hub unit setting has an invalid form: " + env);
    }

    /** 하루 값이 분당 값보다 작으면 기동을 멈춘다(고치기·지우기 각각). */
    @Test
    void anEditDayLimitBelowItsMinuteLimitFailsStartup() {
        var properties = withEdits(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.AI_DELETES_PER_MINUTE_PROPERTY, "3");
        properties.put(DocumentHubUnitSettings.AI_DELETES_PER_DAY_PROPERTY, "2");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .hasMessage("Document hub unit setting has an invalid form: PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY");
    }

    @Test
    void lowerValuesWithinTheCeilingAreAccepted() {
        var properties = new java.util.HashMap<>(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.MAX_DOCUMENTS_PROPERTY, "1");
        properties.put(DocumentHubUnitSettings.MAX_CONTENT_BYTES_PROPERTY, "1");
        properties.put(DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_PROPERTY, "5");
        properties.put(DocumentHubUnitSettings.WEB_WRITES_PER_DAY_PROPERTY, "5");

        var settings = DocumentHubUnitSettings.from(env(properties));

        assertThat(settings.limits().maxDocuments()).isEqualTo(1);
        assertThat(settings.requestLimits().webWritesPerDay()).isEqualTo(5);
    }

    /** 같은 값이 빠지거나 비어 있으면 그 변수 이름만 알리며 멈춘다. */
    @ParameterizedTest
    @ValueSource(strings = {
            DocumentHubUnitSettings.MAX_STORAGE_BYTES_PROPERTY, DocumentHubUnitSettings.MAX_CATEGORIES_PROPERTY,
            DocumentHubUnitSettings.MAX_DOCUMENTS_PROPERTY, DocumentHubUnitSettings.MAX_CONTENT_BYTES_PROPERTY,
            DocumentHubUnitSettings.READS_PER_MINUTE_PROPERTY, DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_PROPERTY,
            DocumentHubUnitSettings.WEB_WRITES_PER_DAY_PROPERTY, DocumentHubUnitSettings.AI_CREATES_PER_MINUTE_PROPERTY,
            DocumentHubUnitSettings.AI_CREATES_PER_DAY_PROPERTY})
    void aMissingOrBlankLimitFailsAndNamesOnlyTheVariable(String property) {
        var missing = new java.util.HashMap<>(LIMIT_PROPERTIES);
        missing.remove(property);
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(missing)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ENV_OF_PROPERTY.get(property))
                .hasMessageNotContaining("10485760");

        var blank = new java.util.HashMap<>(LIMIT_PROPERTIES);
        blank.put(property, "   ");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(blank)))
                .hasMessageContaining(ENV_OF_PROPERTY.get(property));
    }

    /** 부호, 공백, 소수, 지수, 앞자리 0, 자릿수 넘침, 0, 승인 상한 초과는 모두 형식 오류다. 값은 메시지에 없다. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'  60'|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "'60  '|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "+60|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "-1|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "6.0|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "6e1|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "060|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "0|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "61|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "1234567890123|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "99999999999999999999|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "abc|PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE",
            "10485761|PLATFORM_DOCUMENT_HUB_MAX_STORAGE_BYTES",
            "31|PLATFORM_DOCUMENT_HUB_MAX_CATEGORIES"
    })
    void aNonIntegerOrOutOfRangeValueFailsAndNeverEchoesTheValue(String raw, String env) {
        String property = propertyOf(env);
        var properties = new java.util.HashMap<>(LIMIT_PROPERTIES);
        properties.put(property, raw);
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Document hub unit setting has an invalid form: " + env)
                .hasMessageNotContaining(raw.strip());
    }

    @Test
    void aDailyWriteLimitBelowTheMinuteLimitFailsStartup() {
        var properties = new java.util.HashMap<>(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.WEB_WRITES_PER_MINUTE_PROPERTY, "20");
        properties.put(DocumentHubUnitSettings.WEB_WRITES_PER_DAY_PROPERTY, "19");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .hasMessage("Document hub unit setting has an invalid form: PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_DAY");

        var ai = new java.util.HashMap<>(LIMIT_PROPERTIES);
        ai.put(DocumentHubUnitSettings.AI_CREATES_PER_MINUTE_PROPERTY, "10");
        ai.put(DocumentHubUnitSettings.AI_CREATES_PER_DAY_PROPERTY, "9");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(ai)))
                .hasMessage("Document hub unit setting has an invalid form: PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_DAY");
    }

    @Test
    void aDocumentLargerThanTheAccountCapacityFailsStartup() {
        var properties = new java.util.HashMap<>(LIMIT_PROPERTIES);
        properties.put(DocumentHubUnitSettings.MAX_STORAGE_BYTES_PROPERTY, "1000");
        properties.put(DocumentHubUnitSettings.MAX_CONTENT_BYTES_PROPERTY, "1001");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env(properties)))
                .hasMessage("Document hub unit setting has an invalid form: PLATFORM_DOCUMENT_HUB_MAX_CONTENT_BYTES");
    }

    @Test
    void aMissingTableFailsStartupAndNamesTheVariable() {
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("", ALIAS_ARN, "", LIMIT_PROPERTIES)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_TABLE")
                .hasMessageNotContaining("test-");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", "  ", "", LIMIT_PROPERTIES)))
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity",
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:live",
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:$LATEST",
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:7",
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:Document-Hub",
            "ranikun-platform-dev-identity:document-hub",
            "arn:aws:lambda:ap-northeast-2:12345:function:ranikun-platform-dev-identity:document-hub"
    })
    void anAliasOtherThanTheDocumentHubAliasIsRefused(String arn) {
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", arn, "", LIMIT_PROPERTIES)))
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN");
    }

    @Test
    void theOriginListIsExactAndEmptyMeansNoOrigin() {
        var settings = DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN,
                " https://fe.example.test , https://app.example.test:8443 ", LIMIT_PROPERTIES));

        assertThat(settings.allowedOrigins()).containsExactly(
                "https://fe.example.test", "https://app.example.test:8443");
        assertThat(DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN, ",", LIMIT_PROPERTIES))
                .allowedOrigins()).isEqualTo(List.of());
    }

    /** 계약 §7: 정해진 웹 주소만. 개발용 localhost도 허용하지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"*", "https://*.example.test", "http://fe.example.test", "http://localhost:5173",
            "https://fe.example.test/path", "https://fe.example.test/", "https://fe.example.test?x=1",
            "https://user@fe.example.test", "https://user:pass@fe.example.test", "https://fe.example.test#frag",
            "null", "https://"})
    void aWildcardOrNonExactOriginIsRefused(String origin) {
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN, origin,
                LIMIT_PROPERTIES))).hasMessageContaining("PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS");
    }

    private static String propertyOf(String env) {
        return ENV_OF_PROPERTY.entrySet().stream().filter(entry -> entry.getValue().equals(env))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    private static MockEnvironment env(Map<String, String> limits) {
        return env("test-document-hub", ALIAS_ARN, "", limits);
    }

    private static MockEnvironment env(String table, String aliasArn, String origins, Map<String, String> limits) {
        var environment = new MockEnvironment()
                .withProperty(DocumentHubUnitSettings.TABLE_PROPERTY, table)
                .withProperty(DocumentHubUnitSettings.IDENTITY_ALIAS_ARN_PROPERTY, aliasArn)
                .withProperty(DocumentHubUnitSettings.CORS_ORIGINS_PROPERTY, origins);
        limits.forEach(environment::withProperty);
        return environment;
    }
}
