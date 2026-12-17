package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link CredentialPort}의 DynamoDB 구현(YOU-CORE 항목 6). 계약 §3.10 보충 자격증명 확인.
 *
 * <p>모든 분기에서 같은 일을 한다. ConsistentRead GetItem 정확히 2회, {@code matches} 정확히 1회다.
 * 로그인 ID가 없거나, 비밀번호 자격증명이 없거나, loginId가 어긋나면 더미 해시와 비교한다. 그래서 계정 존재 여부가
 * 응답 시간이나 호출 횟수로 드러나지 않는다. 입력 길이 위반(빈 값, 비밀번호 72바이트 초과)은 조회 전에 거부한다.
 * 이 판정은 입력만 보므로 계정 존재 여부를 드러내지 않는다.
 *
 * <p>ACTIVE 확인은 여기서 하지 않는다. Use Case가 ConsistentRead로 account-status를 읽어 판정한다.
 * 저장소 장애는 503에 해당하는 {@link AccountStatusStoreException}으로 던지고, 잘못된 자격증명으로 숨기지 않는다.
 */
public class DynamoCredentialAdapter implements CredentialPort {

    private static final Logger log = LoggerFactory.getLogger(DynamoCredentialAdapter.class);
    static final int MAX_LOGIN_ID_LENGTH = 255;
    static final int MAX_PASSWORD_BYTES = 72;
    /** 계정이 없을 때 조회할 자리 계정. 실제 계정과 겹치지 않도록 무작위로 만든다. */
    private static final UUID DUMMY_ACCOUNT = SecureTokenGenerator.uuidV4();

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final PasswordEncoder encoder;
    private final String dummyHash;

    /**
     * @param encoder 운영에서는 cost 10 BCrypt를 넣는다. 더미 해시도 같은 encoder로 만들어 비용을 맞춘다.
     */
    public DynamoCredentialAdapter(DynamoDbClient dynamo, String identityTable, PasswordEncoder encoder) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.encoder = Objects.requireNonNull(encoder);
        this.dummyHash = encoder.encode(SecureTokenGenerator.urlToken());
    }

    @Override
    public AuthenticatedIdentity authenticate(String loginId, String password) throws InvalidCredentialsException {
        if (!wellFormed(loginId, password)) {
            throw new InvalidCredentialsException();
        }
        Map<String, AttributeValue> login = getItem("LOGIN#" + loginId, "OWNER");
        UUID candidate = login.isEmpty() ? DUMMY_ACCOUNT : parseAccountId(login);
        Map<String, AttributeValue> credential = getItem("ACCT#" + candidate, "CRED#PASSWORD");

        boolean matched = !login.isEmpty() && !credential.isEmpty() && loginId.equals(optionalString(credential, "loginId"));
        String hash = matched ? requiredString(credential, "passwordHash") : dummyHash;
        // 모든 분기에서 정확히 1회 호출한다.
        boolean passwordOk = encoder.matches(password, hash);
        if (!(matched && passwordOk)) {
            // loginId는 개인정보라서 기록하지 않는다. 실패 이유는 외부에서 구분할 수 없다.
            log.warn("Identity login failed");
            throw new InvalidCredentialsException();
        }
        return new AuthenticatedIdentity(candidate, loginId);
    }

    private static boolean wellFormed(String loginId, String password) {
        if (loginId == null || loginId.isBlank() || loginId.length() > MAX_LOGIN_ID_LENGTH) {
            return false;
        }
        return password != null && !password.isEmpty()
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }

    private Map<String, AttributeValue> getItem(String partitionKey, String sortKey) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s(partitionKey), "sk", s(sortKey)))
                    .consistentRead(true)
                    .build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("credential lookup failed", failure);
        }
    }

    private static UUID parseAccountId(Map<String, AttributeValue> login) {
        try {
            return UUID.fromString(requiredString(login, "accountId"));
        } catch (IllegalArgumentException malformed) {
            throw new AccountStatusStoreException("login item has a malformed accountId", malformed);
        }
    }

    private static String requiredString(Map<String, AttributeValue> item, String name) {
        String value = optionalString(item, name);
        if (value == null) {
            throw new AccountStatusStoreException("identity item is missing " + name, null);
        }
        return value;
    }

    private static String optionalString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
