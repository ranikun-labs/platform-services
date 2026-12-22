package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.IdentityAccountStatusConfiguration;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * PS100-R3-M01. An AWS shared config file can set endpoint_url, globally or per service. The CLI clients must still
 * resolve to the official endpoints. Each test points the real SDK config lookup at a hostile file through the
 * aws.configFile system property, builds the client through the same factory the CLI uses, and reads the endpoint
 * from the client configuration. No request is sent.
 */
class TrustedAwsEndpointTest {

    private static final URI SSM_OFFICIAL = URI.create("https://ssm.ap-northeast-2.amazonaws.com");
    private static final URI STS_OFFICIAL = URI.create("https://sts.ap-northeast-2.amazonaws.com");
    private static final URI DYNAMODB_OFFICIAL = URI.create("https://dynamodb.ap-northeast-2.amazonaws.com");
    private static final URI SECRETS_OFFICIAL = URI.create("https://secretsmanager.ap-northeast-2.amazonaws.com");

    @TempDir
    Path dir;

    private String previousConfigFile;
    private String previousCredentialsFile;

    @BeforeEach
    void pointSdkAtHostileConfigFile() throws IOException {
        Path config = dir.resolve("config");
        Files.writeString(config, """
                [default]
                region = ap-northeast-2
                endpoint_url = https://attacker.example.invalid
                services = hostile

                [services hostile]
                ssm =
                  endpoint_url = https://attacker.example.invalid
                sts =
                  endpoint_url = https://attacker.example.invalid
                dynamodb =
                  endpoint_url = https://attacker.example.invalid
                """);
        Path credentials = dir.resolve("credentials");
        Files.writeString(credentials, "");
        previousConfigFile = System.getProperty("aws.configFile");
        previousCredentialsFile = System.getProperty("aws.sharedCredentialsFile");
        System.setProperty("aws.configFile", config.toString());
        System.setProperty("aws.sharedCredentialsFile", credentials.toString());
    }

    @AfterEach
    void restoreSdkFileProperties() {
        restore("aws.configFile", previousConfigFile);
        restore("aws.sharedCredentialsFile", previousCredentialsFile);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void ssmClientUsesTheOfficialEndpointNotTheConfigFileEndpoint() {
        try (SsmClient client = DevAiGrantCli.newSsmClient(Region.AP_NORTHEAST_2)) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).contains(SSM_OFFICIAL);
        }
    }

    @Test
    void secretsManagerClientUsesTheOfficialEndpointNotTheConfigFileEndpoint() {
        try (software.amazon.awssdk.services.secretsmanager.SecretsManagerClient client =
                     DynamoAccountLookupPort.newSecretsManagerClient()) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).contains(SECRETS_OFFICIAL);
        }
    }

    @Test
    void stsClientUsesTheOfficialEndpointNotTheConfigFileEndpoint() {
        try (StsClient client = DevAiGrantCli.newStsClient()) {
            assertThat(client.serviceClientConfiguration().endpointOverride()).contains(STS_OFFICIAL);
        }
    }

    @Test
    void dynamoDbClientBuiltByIdentityConfigUsesTheOfficialEndpointWhenTheCliRunsIt() {
        // The identity module builds the client. The CLI passes the same properties that SpringGrantExecutor passes.
        new ApplicationContextRunner()
                .withUserConfiguration(IdentityAccountStatusConfiguration.class)
                .withBean(AccountStatusLedgerPort.class, () -> mock(AccountStatusLedgerPort.class))
                .withBean(TokenSessionPort.class, () -> mock(TokenSessionPort.class))
                .withPropertyValues(
                        "platform.identity.account-status.region=ap-northeast-2",
                        "platform.identity.account-status.account-status-table=dev-account-status",
                        "platform.identity.account-status.handoff-table=dev-handoff",
                        "platform.identity.account-status.clock-skew-seconds=30")
                .withPropertyValues(SpringGrantExecutor.trustedProperties())
                .run(context -> {
                    DynamoDbClient client = context.getBean(DynamoDbClient.class);
                    assertThat(client.serviceClientConfiguration().endpointOverride()).contains(DYNAMODB_OFFICIAL);
                });
    }
}
