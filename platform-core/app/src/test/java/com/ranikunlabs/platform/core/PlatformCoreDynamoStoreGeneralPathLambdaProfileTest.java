package com.ranikunlabs.platform.core;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusPortAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-561 R2 flag-ON check for the Lambda profile. With {@code platform.identity.general-path.enabled=true} and the
 * Dev AI email key and pending settings present, the context starts with no DataSource and no JPA, and the three
 * general-path ports are bound once each. A missing Dev AI email key fails startup (fail-closed). No AWS or DB call:
 * the endpoint is a closed local port and the email key is fetched lazily, never at startup.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "platform.identity.general-path.enabled=true",
                "platform.identity.dev-ai-auth.identity-table=test-identity",
                "platform.identity.dev-ai-auth.email-key-secret-id=test-email-key-secret",
                "platform.identity.dev-ai-auth.email-key-id=k1",
                "platform.identity.dev-ai-auth.pending-window-seconds=600",
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff",
                "platform.identity.account-status.clock-skew-seconds=30",
                "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
        })
@ActiveProfiles("lambda")
class PlatformCoreDynamoStoreGeneralPathLambdaProfileTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void flagOnStartsWithoutDataSourceOrJpaAndBindsEachGeneralPathPortOnce() {
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        assertThat(context.getBeansOfType(EntityManagerFactory.class)).isEmpty();

        assertThat(context.getBeansOfType(AccountStatusPort.class)).hasSize(1);
        assertThat(context.getBeansOfType(AccountRegistrationPort.class)).hasSize(1);
        assertThat(context.getBeansOfType(CredentialPort.class)).hasSize(1);
        assertThat(context.getBean(AccountStatusPort.class)).isInstanceOf(DynamoAccountStatusPortAdapter.class);
        assertThat(context.getBean(AccountRegistrationPort.class)).isInstanceOf(DynamoAccountRegistrationAdapter.class);
        assertThat(context.getBean(CredentialPort.class)).isInstanceOf(DynamoCredentialAdapter.class);
    }

    @Test
    void flagOnWithoutTheDevAiEmailKeyFailsStartupClosed() {
        // Passed as command-line options (--key=value): they outrank application-lambda.yml. Default properties
        // would lose to the yml placeholders.
        List<String> properties = new ArrayList<>(List.of(
                "--spring.profiles.active=lambda",
                "--PLATFORM_CORE_PORT=0",
                "--platform.identity.general-path.enabled=true",
                "--platform.identity.dev-ai-auth.identity-table=test-identity",
                "--platform.identity.dev-ai-auth.email-key-id=k1",
                "--platform.identity.dev-ai-auth.pending-window-seconds=600",
                "--platform.identity.account-status.region=ap-northeast-2",
                "--platform.identity.account-status.account-status-table=test-account-status",
                "--platform.identity.account-status.handoff-table=test-handoff",
                "--platform.identity.account-status.clock-skew-seconds=30",
                "--platform.identity.account-status.endpoint-override=http://127.0.0.1:9"));

        assertThatThrownBy(() -> new SpringApplicationBuilder(PlatformCoreApplication.class)
                .web(WebApplicationType.NONE)
                .run(properties.toArray(String[]::new)))
                .hasStackTraceContaining("platform.identity.dev-ai-auth.email-key-secret-id");
    }
}
