package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.adapter.persistence.PlatformAccountStatusJpaAdapter;
import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.contract.IdentityPortContractTest;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Contract for {@link AccountStatusPort} (T-02 §3.2 시험, T-09 동등성 시험). The DynamoDB side runs against the
 * in-memory DynamoDB double in this test tree, not DynamoDB Local, so this run does not prove DynamoDB Local
 * behavior. The JPA side uses a mocked repository, not PostgreSQL.
 */
class DynamoAccountStatusPortContractTest extends IdentityPortContractTest<AccountStatusPort> {

    private static final String TABLE = "account-status";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);

    private InMemoryDynamoDb db;

    @Override
    protected AccountStatusPort createPort() {
        db = new InMemoryDynamoDb(Map.of(TABLE, List.of("accountId")));
        AccountStatusMirrorPort mirror = new DynamoAccountStatusMirrorAdapter(db, TABLE, CLOCK);
        return new DynamoAccountStatusPortAdapter(mirror);
    }

    private static Map<String, AttributeValue> key(UUID accountId) {
        return Map.of("accountId", AttributeValue.builder().s(accountId.toString()).build());
    }

    private void seedStatus(UUID accountId, String status) {
        db.putRaw(TABLE, Map.of(
                "accountId", AttributeValue.builder().s(accountId.toString()).build(),
                "accountStatus", AttributeValue.builder().s(status).build(),
                "version", AttributeValue.builder().n("1").build()));
    }

    private static Optional<AccountStatus> jpaStatus(UUID accountId, Optional<AccountStatus> stored) {
        PlatformAccountJpaRepository repository = mock(PlatformAccountJpaRepository.class);
        if (stored.isPresent()) {
            PlatformAccountEntity entity = mock(PlatformAccountEntity.class);
            when(entity.getStatus()).thenReturn(stored.get());
            when(repository.findById(accountId)).thenReturn(Optional.of(entity));
        } else {
            when(repository.findById(accountId)).thenReturn(Optional.empty());
        }
        return new PlatformAccountStatusJpaAdapter(repository).findStatus(accountId);
    }

    @Test
    void missingRowReadsAsEmptyNotAnError() throws Exception {
        UUID account = UUID.randomUUID();
        AccountStatusPort port = createPort();

        assertThat(port.findStatus(account)).isEmpty();
        assertThat(jpaStatus(account, Optional.empty())).isEmpty();
    }

    @Test
    void unknownStatusValueIsRejectedFailClosed() throws Exception {
        UUID account = UUID.randomUUID();
        AccountStatusPort port = createPort();
        seedStatus(account, "BANNED");

        assertThatThrownBy(() -> port.findStatus(account)).isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void sameStoredStatusGivesTheSameVerdictOnBothAdapters() throws Exception {
        for (AccountStatus status : AccountStatus.values()) {
            UUID account = UUID.randomUUID();
            AccountStatusPort dynamo = createPort();
            seedStatus(account, status.name());

            Optional<AccountStatus> fromDynamo = dynamo.findStatus(account);
            Optional<AccountStatus> fromJpa = jpaStatus(account, Optional.of(status));

            assertThat(fromDynamo).as("status %s", status).isEqualTo(fromJpa).contains(status);
        }
    }

    @Test
    void readReflectsTheLatestWriteToTheRow() throws Exception {
        UUID account = UUID.randomUUID();
        AccountStatusPort port = createPort();
        seedStatus(account, "ACTIVE");
        assertThat(port.findStatus(account)).contains(AccountStatus.ACTIVE);

        db.setAttribute(TABLE, key(account), "accountStatus", AttributeValue.builder().s("SUSPENDED").build());

        assertThat(port.findStatus(account)).contains(AccountStatus.SUSPENDED);
    }

    /** Proves the ConsistentRead flag on the request itself, not just the observed value. */
    @Test
    void readIssuesAConsistentReadRequest() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
        AccountStatusPort port = new DynamoAccountStatusPortAdapter(
                new DynamoAccountStatusMirrorAdapter(dynamo, TABLE, CLOCK));

        assertThat(port.findStatus(UUID.randomUUID())).isEmpty();

        ArgumentCaptor<GetItemRequest> request = ArgumentCaptor.forClass(GetItemRequest.class);
        verify(dynamo).getItem(request.capture());
        assertThat(request.getValue().consistentRead()).isTrue();
    }
}

