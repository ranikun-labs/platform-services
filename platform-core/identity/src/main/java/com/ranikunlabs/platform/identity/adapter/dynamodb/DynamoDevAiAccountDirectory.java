package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** {@link DevAiAccountDirectory}의 DynamoDB 구현. ConsistentRead GetItem만 쓴다. */
public class DynamoDevAiAccountDirectory implements DevAiAccountDirectory {

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final EmailIndexKeyer emailKeyer;

    public DynamoDevAiAccountDirectory(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer) {
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public Optional<UUID> accountIdByLoginId(String normalizedLoginId) {
        Map<String, AttributeValue> item = get("LOGIN#" + normalizedLoginId, "OWNER");
        if (item.isEmpty() || item.get("accountId") == null || item.get("accountId").s() == null
                || item.containsKey(DynamoAccountRegistrationAdapter.SERVER_ISSUED)) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(item.get("accountId").s()));
        } catch (IllegalArgumentException malformed) {
            throw new AccountStatusStoreException("login item has a malformed accountId", malformed);
        }
    }

    @Override
    public Optional<UUID> accountIdByEmail(String normalizedEmail) {
        AttributeValue owner = get("EMAIL#" + emailKeyer.indexKey(normalizedEmail), "OWNER").get("accountId");
        try {
            return owner == null || owner.s() == null ? Optional.empty() : Optional.of(UUID.fromString(owner.s()));
        } catch (IllegalArgumentException malformed) {
            // 한 행이 깨졌다고 그 이메일만 다른 응답을 받지 않게 한다.
            return Optional.empty();
        }
    }

    @Override
    public Optional<String> primaryEmail(UUID accountId) {
        Map<String, AttributeValue> item = get("ACCT#" + accountId, "PROFILE");
        AttributeValue email = item.get("primaryEmail");
        return email == null || email.s() == null ? Optional.empty() : Optional.of(email.s());
    }

    @Override
    public boolean ownsEmailLock(UUID accountId) {
        Optional<String> email = primaryEmail(accountId);
        if (email.isEmpty()) {
            return false;
        }
        Map<String, AttributeValue> lock = get("EMAIL#" + emailKeyer.indexKey(email.get()), "OWNER");
        AttributeValue owner = lock.get("accountId");
        return owner != null && accountId.toString().equals(owner.s());
    }

    private Map<String, AttributeValue> get(String pk, String sk) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", AttributeValue.builder().s(pk).build(), "sk", AttributeValue.builder().s(sk).build()))
                    .consistentRead(true)
                    .build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("dev ai directory lookup failed", failure);
        }
    }
}
