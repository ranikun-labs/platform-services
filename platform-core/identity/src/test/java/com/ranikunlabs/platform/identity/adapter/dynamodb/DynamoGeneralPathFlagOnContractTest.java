package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-561 R2 context-level contract. The flag-ON context is built with an in-memory DynamoDB double in place of the
 * real client, so the {@link AccountStatusPort} that the context exposes is exercised, not a bare adapter. Same
 * §3.2 cases as {@link DynamoAccountStatusPortContractTest}: a missing row reads as empty, an unknown status value
 * is rejected. No AWS call is made.
 */
class DynamoGeneralPathFlagOnContractTest {

    private static final String TABLE = "test-account-status";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(TABLE, List.of("accountId")));

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(IdentityDynamoStoreConfiguration.class)
            .withBean(DynamoDbClient.class, () -> db)
            .withBean(AccountStatusMirrorPort.class, () -> new DynamoAccountStatusMirrorAdapter(db, TABLE, CLOCK))
            .withBean(PasswordEncoder.class, BCryptPasswordEncoder::new)
            .withPropertyValues(
                    "platform.identity.store=dynamodb",
                    "platform.identity.account-status.enabled=true",
                    "platform.identity.account-status.region=ap-northeast-2",
                    "platform.identity.account-status.account-status-table=" + TABLE,
                    "platform.identity.account-status.handoff-table=test-handoff",
                    "platform.identity.account-status.clock-skew-seconds=30",
                    "platform.identity.account-status.endpoint-override=http://127.0.0.1:9",
                    "platform.identity.general-path.enabled=true",
                    "platform.identity.dev-ai-auth.identity-table=test-identity",
                    "platform.identity.dev-ai-auth.email-key-secret-id=test-email-key-secret",
                    "platform.identity.dev-ai-auth.email-key-id=k1",
                    "platform.identity.dev-ai-auth.pending-window-seconds=600");

    private void seed(UUID account, String status) {
        db.putRaw(TABLE, Map.of(
                "accountId", AttributeValue.builder().s(account.toString()).build(),
                "accountStatus", AttributeValue.builder().s(status).build(),
                "version", AttributeValue.builder().n("1").build()));
    }

    @Test
    void contextExposedStatusPortReadsStoredStatusAndMissingRowAsEmpty() {
        UUID stored = UUID.randomUUID();
        seed(stored, AccountStatus.SUSPENDED.name());
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            AccountStatusPort port = context.getBean(AccountStatusPort.class);

            assertThat(port.findStatus(stored)).contains(AccountStatus.SUSPENDED);
            assertThat(port.findStatus(UUID.randomUUID())).isEqualTo(Optional.empty());
        });
    }

    @Test
    void contextExposedStatusPortRejectsAnUnknownStatusValue() {
        UUID broken = UUID.randomUUID();
        seed(broken, "BANNED");
        runner.run(context -> {
            AccountStatusPort port = context.getBean(AccountStatusPort.class);
            assertThatThrownBy(() -> port.findStatus(broken)).isInstanceOf(AccountStatusStoreException.class);
        });
    }
}
