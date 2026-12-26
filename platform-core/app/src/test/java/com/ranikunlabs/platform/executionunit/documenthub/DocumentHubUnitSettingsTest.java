package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class DocumentHubUnitSettingsTest {

    private static final String ALIAS_ARN =
            "arn:aws:lambda:ap-northeast-2:123456789012:function:ranikun-platform-dev-identity:document-hub";

    @Test
    void readsTheTableAndTheIdentityFunctionWithoutTheAlias() {
        var settings = DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN, ""));

        assertThat(settings.table()).isEqualTo("test-document-hub");
        assertThat(settings.identityFunctionName()).isEqualTo("ranikun-platform-dev-identity");
        assertThat(settings.allowedOrigins()).isEmpty();
    }

    @Test
    void aMissingRequiredSettingFailsAndNamesOnlyTheVariable() {
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("", ALIAS_ARN, "")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_TABLE")
                .hasMessageNotContaining("test-");
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", "  ", "")))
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
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", arn, "")))
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN");
    }

    @Test
    void theOriginListIsExactAndEmptyMeansNoOrigin() {
        var settings = DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN,
                " https://fe.example.test , https://app.example.test:8443 ,http://localhost:5173"));

        assertThat(settings.allowedOrigins()).containsExactly(
                "https://fe.example.test", "https://app.example.test:8443", "http://localhost:5173");
        assertThat(DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN, ",")).allowedOrigins())
                .isEqualTo(List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "https://*.example.test", "http://fe.example.test", "https://fe.example.test/path",
            "https://fe.example.test/", "null", "https://"})
    void aWildcardOrNonExactOriginIsRefused(String origin) {
        assertThatThrownBy(() -> DocumentHubUnitSettings.from(env("test-document-hub", ALIAS_ARN, origin)))
                .hasMessageContaining("PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS");
    }

    private static MockEnvironment env(String table, String aliasArn, String origins) {
        return new MockEnvironment()
                .withProperty(DocumentHubUnitSettings.TABLE_PROPERTY, table)
                .withProperty(DocumentHubUnitSettings.IDENTITY_ALIAS_ARN_PROPERTY, aliasArn)
                .withProperty(DocumentHubUnitSettings.CORS_ORIGINS_PROPERTY, origins);
    }
}
