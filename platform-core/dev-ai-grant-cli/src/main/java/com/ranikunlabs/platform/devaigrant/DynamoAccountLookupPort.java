package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.devai.SecretsManagerSecretFetcher;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Production read port for {@link DevAiAccountLookupCommand}. It reads the identity table (EMAIL# lock) and the account
 * status table (through the same adapter the service uses). Every read is strongly consistent. Nothing is written.
 *
 * <p>The email index key comes from {@link HmacEmailIndexKeyer}, the same path as the service. Its HMAC key is fetched
 * from Secrets Manager on first use, so the operator role needs {@code secretsmanager:GetSecretValue} on that one ARN.
 */
final class DynamoAccountLookupPort implements DevAiAccountLookupCommand.Port {

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final DynamoAccountStatusStoreAdapter statusStore;
    private final EmailIndexKeyer keyer;

    DynamoAccountLookupPort(DynamoDbClient dynamo, String identityTable, String accountStatusTable, EmailIndexKeyer keyer) {
        this.dynamo = dynamo;
        this.identityTable = identityTable;
        this.statusStore = new DynamoAccountStatusStoreAdapter(dynamo, accountStatusTable, identityTable, Clock.systemUTC());
        this.keyer = keyer;
    }

    /** Builds the production port. Called only after every gate has passed. */
    static DevAiAccountLookupCommand.PortFactory factory() {
        return (target, emailKeySecretId, emailKeyId) -> {
            DynamoDbClient dynamo = DynamoDbClient.builder()
                    .region(TrustedAwsEndpoints.REGION)
                    .endpointOverride(TrustedAwsEndpoints.DYNAMODB)
                    .build();
            var fetcher = new SecretsManagerSecretFetcher(DynamoAccountLookupPort::newSecretsManagerClient);
            var keyer = new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex(emailKeySecretId, emailKeyId, fetcher));
            return new DynamoAccountLookupPort(dynamo, target.identityTable(), target.accountStatusTable(), keyer);
        };
    }

    /** Official regional endpoint set on the builder, so a shared config endpoint_url cannot redirect the key read. */
    static SecretsManagerClient newSecretsManagerClient() {
        return SecretsManagerClient.builder()
                .region(TrustedAwsEndpoints.REGION)
                .endpointOverride(TrustedAwsEndpoints.SECRETS_MANAGER)
                .build();
    }

    @Override
    public Optional<DevAiAccountLookupCommand.EmailLock> findEmailLock(String normalizedEmail) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of(
                            "pk", AttributeValue.builder().s("EMAIL#" + keyer.indexKey(normalizedEmail)).build(),
                            "sk", AttributeValue.builder().s("OWNER").build()))
                    .consistentRead(true)
                    .build()).item();
        } catch (SdkException failure) {
            throw new IllegalStateException("email lock lookup failed", failure);
        }
        if (item == null || item.isEmpty()) {
            return Optional.empty();
        }
        AttributeValue owner = item.get("accountId");
        if (owner == null || owner.s() == null) {
            return Optional.empty();
        }
        UUID accountId;
        try {
            accountId = UUID.fromString(owner.s());
        } catch (IllegalArgumentException malformed) {
            throw new IllegalStateException("email lock has a malformed accountId", null);
        }
        return Optional.of(new DevAiAccountLookupCommand.EmailLock(accountId, item.containsKey("verifiedAt")));
    }

    @Override
    public Optional<AccountStatusMirror> readStatus(UUID accountId) {
        return statusStore.read(accountId);
    }

    @Override
    public void close() {
        dynamo.close();
    }
}
