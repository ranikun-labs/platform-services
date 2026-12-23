package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.CredentialCheckpoint;
import com.ranikunlabs.platform.identity.application.port.CredentialCheckpointPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link CredentialCheckpointPort}의 DynamoDB 구현(RPL-559). GetItem만 쓴다.
 * 로그인 ID가 없어도 같은 횟수로 읽어, 읽기 횟수로 계정 존재가 드러나지 않게 한다.
 */
public class DynamoCredentialCheckpointReader implements CredentialCheckpointPort {

    static final String VERSION = "credentialRevision";
    static final String CREDENTIAL_SK = "CRED#PASSWORD";
    /** 로그인 ID가 없을 때 읽을 자리 계정. 실제 계정과 겹치지 않도록 무작위로 만든다. */
    private static final UUID ABSENT_ACCOUNT = SecureTokenGenerator.uuidV4();

    private final DynamoDbClient dynamo;
    private final String identityTable;

    public DynamoCredentialCheckpointReader(DynamoDbClient dynamo, String identityTable) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public CredentialCheckpoint read(String loginId) {
        // 비밀번호 확인이 형식 때문에 거부할 로그인 ID는 읽지 않는다.
        if (loginId == null || loginId.isBlank() || loginId.length() > DynamoCredentialAdapter.MAX_LOGIN_ID_LENGTH) {
            return CredentialCheckpoint.NONE;
        }
        Map<String, AttributeValue> login = getItem("LOGIN#" + loginId, "OWNER");
        try {
            UUID account = login.isEmpty() ? ABSENT_ACCOUNT : UUID.fromString(login.get("accountId").s());
            Map<String, AttributeValue> credential = getItem("ACCT#" + account, CREDENTIAL_SK);
            if (credential.isEmpty()) {
                return CredentialCheckpoint.NONE;
            }
            AttributeValue version = credential.get(VERSION);
            return new CredentialCheckpoint(account, version == null ? 0 : Long.parseLong(version.n()));
        } catch (IllegalArgumentException | NullPointerException malformed) {
            // 원인에는 저장된 값이 들어 있을 수 있어 싣지 않는다.
            throw new TokenSessionStoreException("credential checkpoint row is malformed");
        }
    }

    private Map<String, AttributeValue> getItem(String pk, String sk) {
        try {
            return dynamo.getItem(GetItemRequest.builder().tableName(identityTable).consistentRead(true)
                    .key(Map.of("pk", AttributeValue.fromS(pk), "sk", AttributeValue.fromS(sk))).build()).item();
        } catch (SdkException failure) {
            throw new TokenSessionStoreException("credential checkpoint read failed", failure);
        }
    }
}
