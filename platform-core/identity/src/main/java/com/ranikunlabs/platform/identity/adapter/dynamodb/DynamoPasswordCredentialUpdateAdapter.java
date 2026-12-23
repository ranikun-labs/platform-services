package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.PasswordCredentialUpdatePort;
import com.ranikunlabs.platform.identity.application.port.UpdatedPasswordCredential;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.Reason;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link PasswordCredentialUpdatePort}의 DynamoDB 구현(RPL-559). 자격증명 행의 해시만 바꾸고 버전을 1 올린다.
 *
 * <p>쓰기는 TransactWriteItems 1회다: [0] 계정이 ACTIVE인지 확인, [1] 읽은 버전과 해시 그대로일 때만 갱신.
 * 그래서 읽은 뒤 정지되거나 다른 변경이 먼저 끝나면 아무것도 쓰지 않는다.
 *
 * <p>진 쪽은 다시 읽어 덮어쓰지 않고 실패로 끝낸다(JPA의 버전 충돌과 같다). 저장 결과를 알 수 없을 때도 예외이며 성공으로 답하지 않는다.
 * 예외와 로그에는 비밀번호, 해시, 계정 식별자를 싣지 않는다.
 *
 * <p>현재 비밀번호 확인과 세션 회수는 이 포트의 일이 아니다. 호출하는 Use Case가 {@code CredentialPort}와 {@code TokenSessionPort}로 한다.
 */
public class DynamoPasswordCredentialUpdateAdapter implements PasswordCredentialUpdatePort {

    private static final String REVISION = "credentialRevision";
    private static final String HASH = "passwordHash";
    private static final int STATUS_INDEX = 0;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final PasswordEncoder encoder;
    private final DynamoTransactions transactions;

    public DynamoPasswordCredentialUpdateAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                                 PasswordEncoder encoder, long retryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.encoder = Objects.requireNonNull(encoder);
        this.transactions = new DynamoTransactions(dynamo, retryDelayMillis);
    }

    @Override
    public UpdatedPasswordCredential updatePassword(UUID accountId, String rawPassword)
            throws IdentityAccountNotFoundException {
        Objects.requireNonNull(accountId);
        Map<String, AttributeValue> key = Map.of("pk", s("ACCT#" + accountId), "sk", s("CRED#PASSWORD"));
        Map<String, AttributeValue> credential = read(identityTable, key, Reason.IDENTITY_TABLE);
        if (credential.isEmpty()) {
            throw new IdentityAccountNotFoundException();
        }
        long revision = revision(credential);
        AttributeValue currentHash = credential.get(HASH);
        if (currentHash == null || currentHash.s() == null) {
            throw new AccountStatusStoreException(Reason.MALFORMED_ITEM, "credential item is missing its hash", null);
        }

        String encoded = encoder.encode(rawPassword);
        Map<String, AttributeValue> values = new HashMap<>(Map.of(
                ":old", currentHash, ":new", s(encoded), ":next", n(revision + 1)));
        // 버전이 없는 행은 0으로 본다. 해시도 비교해 버전을 올리지 않는 쓰기와 겹쳐도 덮어쓰지 않는다.
        String unchanged = "#h = :old AND attribute_not_exists(#r)";
        if (credential.containsKey(REVISION)) {
            unchanged = "#h = :old AND #r = :read";
            values.put(":read", n(revision));
        }
        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(List.of(
                DynamoTransactions.check(accountStatusTable, statusKey(accountId), "#s = :active",
                        Map.of("#s", "accountStatus"), Map.of(":active", s("ACTIVE"))),
                DynamoTransactions.update(identityTable, key, "SET #h = :new, #r = :next", unchanged,
                        Map.of("#h", HASH, "#r", REVISION), values)),
                SecureTokenGenerator.uuidV4().toString());
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> new UpdatedPasswordCredential(encoded);
            case DynamoTransactions.ConditionFailed failed when failed.index() == STATUS_INDEX -> throw statusRefusal(accountId);
            case DynamoTransactions.ConditionFailed ignored ->
                    throw new AccountStatusStoreException(Reason.IDENTITY_TABLE, "credential changed concurrently", null);
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException(Reason.IDENTITY_TABLE, "credential update kept conflicting", null);
        };
    }

    /** 세션 저장소의 거절과 같다: 상태 행이 없으면 없는 계정, ACTIVE가 아니면 자격증명 실패. */
    private RuntimeException statusRefusal(UUID accountId) {
        return read(accountStatusTable, statusKey(accountId), Reason.STATUS_TABLE).isEmpty()
                ? new IdentityAccountNotFoundException() : new InvalidCredentialsException();
    }

    private Map<String, AttributeValue> read(String table, Map<String, AttributeValue> key, Reason reason) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException(reason, "credential update read failed", failure);
        }
    }

    private static long revision(Map<String, AttributeValue> credential) {
        AttributeValue value = credential.get(REVISION);
        if (value == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException(Reason.MALFORMED_ITEM, "credential revision is malformed", null);
        }
    }

    private static Map<String, AttributeValue> statusKey(UUID accountId) {
        return Map.of("accountId", s(accountId.toString()));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
