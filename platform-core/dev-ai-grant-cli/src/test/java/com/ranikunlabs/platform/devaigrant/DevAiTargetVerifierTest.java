package com.ranikunlabs.platform.devaigrant;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Target check for RPL-447 PS100-R2-M01. Environment values that claim {@code dev} must still point at the trusted
 * DEV Aurora and DynamoDB. Every case uses in-memory values, so no test opens a connection.
 */
class DevAiTargetVerifierTest {

    private static final String HOST = "dev-aurora.cluster-test.ap-northeast-2.rds.amazonaws.com";
    private static final String URL = "jdbc:postgresql://" + HOST + ":5432/identity";

    private static final TrustedDevTarget TARGET = new TrustedDevTarget(
            "123456789012",
            Set.of("arn:aws:sts::123456789012:assumed-role/dev-ai-operator"),
            "ap-northeast-2",
            HOST,
            "identity",
            "dev-account-status",
            "dev-handoff",
            null);

    private static final TrustedDevTarget DYNAMO_TARGET = new TrustedDevTarget(
            "123456789012",
            Set.of("arn:aws:sts::123456789012:assumed-role/dev-ai-operator"),
            "ap-northeast-2",
            null,
            null,
            "dev-account-status",
            "dev-handoff",
            "dev-identity");

    private static Map<String, String> dynamoMatching() {
        Map<String, String> values = new HashMap<>();
        values.put(DevAiTargetVerifier.KEY_STORE, "dynamodb");
        values.put(DevAiTargetVerifier.KEY_LEDGER_OPT_IN, "true");
        values.put(DevAiTargetVerifier.KEY_IDENTITY_TABLE, "dev-identity");
        values.put(DevAiTargetVerifier.KEY_REGION, "ap-northeast-2");
        values.put(DevAiTargetVerifier.KEY_ACCOUNT_STATUS_TABLE, "dev-account-status");
        values.put(DevAiTargetVerifier.KEY_HANDOFF_TABLE, "dev-handoff");
        values.put(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE, "https://dynamodb.ap-northeast-2.amazonaws.com");
        return values;
    }

    private static Map<String, String> matching() {
        Map<String, String> values = new HashMap<>();
        values.put(DevAiTargetVerifier.KEY_STORE, "jpa");
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, URL);
        values.put(DevAiTargetVerifier.KEY_REGION, "ap-northeast-2");
        values.put(DevAiTargetVerifier.KEY_ACCOUNT_STATUS_TABLE, "dev-account-status");
        values.put(DevAiTargetVerifier.KEY_HANDOFF_TABLE, "dev-handoff");
        values.put(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE, "https://dynamodb.ap-northeast-2.amazonaws.com");
        return values;
    }

    private static void verify(Map<String, String> values) {
        DevAiTargetVerifier.verify(TARGET, values::get);
    }

    @Test
    void dynamoModePassesWithMatchingStoreAndIdentityTableAndIgnoresAurora() {
        Map<String, String> values = dynamoMatching();
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, "jdbc:postgresql://prod-aurora.example.internal:5432/identity");
        assertThatCode(() -> DevAiTargetVerifier.verify(DYNAMO_TARGET, values::get, StoreMode.DYNAMODB))
                .doesNotThrowAnyException();
    }

    @Test
    void dynamoModeRefusesWhenTheStoreSettingIsNotDynamodb() {
        Map<String, String> values = dynamoMatching();
        values.put(DevAiTargetVerifier.KEY_STORE, "jpa");
        assertThatThrownBy(() -> DevAiTargetVerifier.verify(DYNAMO_TARGET, values::get, StoreMode.DYNAMODB))
                .isInstanceOf(TargetMismatchException.class);
    }

    // FAIL to PASS (R1 MAJOR): JPA mode must refuse when the effective store setting is dynamodb.
    @Test
    void jpaModeRefusesWhenTheEffectiveStoreSettingIsDynamodb() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_STORE, "dynamodb");
        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class);
    }

    // FAIL to PASS: a missing store setting is refused in JPA mode too (no implicit default).
    @Test
    void jpaModeRefusesWhenTheStoreSettingIsMissing() {
        Map<String, String> values = matching();
        values.remove(DevAiTargetVerifier.KEY_STORE);
        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class);
    }

    // FAIL to PASS (R1 MAJOR): an effective DynamoDB ledger opt-in in JPA mode would reach unverified identity writes.
    @Test
    void jpaModeRefusesWhenTheDynamoLedgerOptInIsTrue() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_LEDGER_OPT_IN, "true");
        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class);
    }

    // FAIL to PASS: DynamoDB mode requires the opt-in to be exactly true (missing or false is refused).
    @Test
    void dynamoModeRefusesWhenTheOptInIsMissingOrNotTrue() {
        Map<String, String> missing = dynamoMatching();
        missing.remove(DevAiTargetVerifier.KEY_LEDGER_OPT_IN);
        assertThatThrownBy(() -> DevAiTargetVerifier.verify(DYNAMO_TARGET, missing::get, StoreMode.DYNAMODB))
                .isInstanceOf(TargetMismatchException.class);
        Map<String, String> off = dynamoMatching();
        off.put(DevAiTargetVerifier.KEY_LEDGER_OPT_IN, "false");
        assertThatThrownBy(() -> DevAiTargetVerifier.verify(DYNAMO_TARGET, off::get, StoreMode.DYNAMODB))
                .isInstanceOf(TargetMismatchException.class);
    }

    @Test
    void dynamoModeRefusesAnIdentityTableOutsideTheDevTarget() {
        Map<String, String> values = dynamoMatching();
        values.put(DevAiTargetVerifier.KEY_IDENTITY_TABLE, "prod-identity");
        assertThatThrownBy(() -> DevAiTargetVerifier.verify(DYNAMO_TARGET, values::get, StoreMode.DYNAMODB))
                .isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("identity");
    }

    @Test
    void matchingDevTargetPasses() {
        assertThatCode(() -> verify(matching())).doesNotThrowAnyException();
    }

    @Test
    void tlsOptionsAreAllowedInTheAuroraUrl() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, URL + "?sslmode=verify-full&sslrootcert=/etc/ssl/ca.pem");

        assertThatCode(() -> verify(values)).doesNotThrowAnyException();
    }

    @Test
    void auroraHostOtherThanTheDevTargetIsRefusedEvenIfEnvDeclaresDev() {
        // The env label is "dev", but the connection would go to a different cluster.
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, "jdbc:postgresql://prod-aurora.example.internal:5432/identity");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("호스트");
    }

    @Test
    void auroraDatabaseOtherThanTheDevTargetIsRefused() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, "jdbc:postgresql://" + HOST + ":5432/other_db");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("데이터베이스");
    }

    @Test
    void hostOverrideInTheUrlQueryIsRefused() {
        // A query key such as host or user could move the connection away from the checked host.
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, URL + "?host=prod-aurora.example.internal");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class);
    }

    @Test
    void multiHostOrNonPostgresUrlIsRefused() {
        Map<String, String> multi = matching();
        multi.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, "jdbc:postgresql://" + HOST + ",other-host/identity");
        assertThatThrownBy(() -> verify(multi)).isInstanceOf(TargetMismatchException.class);

        Map<String, String> other = matching();
        other.put(DevAiTargetVerifier.KEY_DATASOURCE_URL, "jdbc:mysql://" + HOST + "/identity");
        assertThatThrownBy(() -> verify(other)).isInstanceOf(TargetMismatchException.class);
    }

    @Test
    void missingAuroraUrlIsRefused() {
        Map<String, String> values = matching();
        values.remove(DevAiTargetVerifier.KEY_DATASOURCE_URL);

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class);
    }

    @Test
    void dynamoRegionOtherThanTheDevTargetIsRefused() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_REGION, "us-east-1");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("리전");
    }

    @Test
    void dynamoTableNamesOtherThanTheDevTargetAreRefused() {
        Map<String, String> account = matching();
        account.put(DevAiTargetVerifier.KEY_ACCOUNT_STATUS_TABLE, "prod-account-status");
        assertThatThrownBy(() -> verify(account)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("사본 테이블");

        Map<String, String> handoff = matching();
        handoff.put(DevAiTargetVerifier.KEY_HANDOFF_TABLE, "prod-handoff");
        assertThatThrownBy(() -> verify(handoff)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("핸드오프 테이블");
    }

    @Test
    void endpointOverrideIsRefusedBecauseItCanRedirectDynamoDb() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE, "https://attacker.example.internal");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("엔드포인트");
    }

    @Test
    void dynamoEndpointPinnedToTheOfficialUriIsAccepted() {
        // A blank or missing pin is refused too. An empty override would let the profile endpoint_url decide.
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE, "https://dynamodb.ap-northeast-2.amazonaws.com");

        assertThatCode(() -> verify(values)).doesNotThrowAnyException();
    }

    @Test
    void blankOrMissingDynamoEndpointPinIsRefused() {
        // A blank or missing pin would make the identity module skip the override and use the profile endpoint.
        Map<String, String> blank = matching();
        blank.put(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE, "");
        assertThatThrownBy(() -> verify(blank)).isInstanceOf(TargetMismatchException.class);

        Map<String, String> missing = matching();
        missing.remove(DevAiTargetVerifier.KEY_ENDPOINT_OVERRIDE);
        assertThatThrownBy(() -> verify(missing)).isInstanceOf(TargetMismatchException.class);
    }

    @Test
    void mismatchMessagesNeverPrintTheConfiguredValue() {
        Map<String, String> values = matching();
        values.put(DevAiTargetVerifier.KEY_REGION, "secret-region-value");

        assertThatThrownBy(() -> verify(values)).isInstanceOf(TargetMismatchException.class)
                .satisfies(error -> org.assertj.core.api.Assertions.assertThat(error.getMessage())
                        .doesNotContain("secret-region-value"));
    }

    @Test
    void targetPathsAreFixedInCodeUnderTheDevAiGrantPrefix() {
        // The seven parameter paths are compile-time constants. No environment value can move them (RPL-447).
        org.assertj.core.api.Assertions.assertThat(TrustedDevTarget.PATHS).containsExactly(
                "/dev/platform/devai-grant/aws-account-id",
                "/dev/platform/devai-grant/operator-role-arn",
                "/dev/platform/devai-grant/region",
                "/dev/platform/devai-grant/aurora-host",
                "/dev/platform/devai-grant/aurora-database",
                "/dev/platform/devai-grant/account-status-table",
                "/dev/platform/devai-grant/handoff-table");
    }
}
