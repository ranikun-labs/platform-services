package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link GoogleAccountPort}의 DynamoDB 구현(RPL-557). 기존 키 형식을 그대로 쓴다.
 *
 * <p>신규 가입 Transact 항목 순서(고정): [0] EMAIL# 잠금(HMAC 키, 인증 완료 시각 기록) [1] EXT#google#sub 잠금
 * [2] PROFILE [3] ACCT 역참조 EXT#google#sub(linkedAt) [4] account-status ACTIVE version 1 [5] 감사.
 * LOGIN#·CRED#PASSWORD·GRANT_PENDING#은 쓰지 않는다. 그래서 Beta 권한은 자동으로 붙지 않는다.
 *
 * <p>[0]의 조건은 "잠금이 없거나 인증 완료가 아님"이다. 인증 전 잠금(비밀번호 가입의 pending)은 Google 검증 소유자가 인수한다.
 * 인수된 잠금의 기존 가입은 이메일 확인 Transact의 {@code accountId = :acct} 조건 때문에 나중에 실패한다(선점 무력화).
 * [1]이 실패하면 같은 sub의 동시 가입이므로 다시 읽는다. 그 밖의 실패는 장애로 끝낸다.
 */
public class DynamoGoogleAccountAdapter implements GoogleAccountPort {

    static final int SCHEMA_VERSION = 1;
    /** 외부 계정 잠금 키(계약 §4.2). 이메일 평문은 키·속성 어디에도 쓰지 않는다. */
    static final String EXT_PREFIX = "EXT#google#";
    private static final int MAX_ATTEMPTS = 3;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final EmailIndexKeyer emailKeyer;
    private final DynamoTransactions transactions;

    public DynamoGoogleAccountAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                      Clock clock, EmailIndexKeyer emailKeyer, long conflictRetryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    @Override
    public Resolution resolve(String sub, String normalizedEmail, UUID candidateAccountId, long now, boolean emailAuthoritative) {
        String emailPk = "EMAIL#" + emailKeyer.indexKey(normalizedEmail);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Map<String, AttributeValue> linked = get(identityTable, Map.of("pk", s(EXT_PREFIX + sub), "sk", s("OWNER")));
            if (!linked.isEmpty()) {
                // 이미 연결된 외부 계정은 이메일 권위 조건 없이 로그인한다.
                return new Linked(UUID.fromString(linked.get("accountId").s()));
            }
            if (!emailAuthoritative) {
                // 권위 없는 이메일로는 가입·잠금 인수·email_in_use 판정을 하지 않는다.
                return new NotAuthoritative();
            }
            Map<String, AttributeValue> emailOwner = get(identityTable, Map.of("pk", s(emailPk), "sk", s("OWNER")));
            if (!emailOwner.isEmpty() && emailOwner.containsKey("verifiedAt")) {
                // 같은 이메일의 인증 완료 계정이 있다. 자동 연결하지 않는다.
                return new EmailInUse();
            }
            Resolution created = tryCreate(sub, normalizedEmail, emailPk, candidateAccountId, now);
            if (created != null) {
                return created;
            }
            // 외부 계정 잠금 경쟁에서 졌다. 다시 읽으면 상대 계정이 보인다.
        }
        throw new AccountStatusStoreException("google account resolution kept conflicting", new IllegalStateException("conflict"));
    }

    /** null이면 외부 계정 잠금 경쟁에서 졌다는 뜻이다(호출자가 다시 읽는다). */
    private Resolution tryCreate(String sub, String email, String emailPk, UUID accountId, long now) {
        String acct = accountId.toString();
        String auditSk = "AUDIT#" + clock.instant() + "#" + SecureTokenGenerator.uuidV4();
        List<TransactWriteItem> items = List.of(
                // [0] 인증 완료가 아닌 잠금만 인수한다(없거나 pending).
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(emailPk), "sk", s("OWNER"),
                                "accountId", s(acct), "verifiedAt", n(now),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk) OR attribute_not_exists(#va)",
                        Map.of("#pk", "pk", "#va", "verifiedAt"), Map.of()),
                // [1] 외부 계정 잠금(sub당 한 계정)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(EXT_PREFIX + sub), "sk", s("OWNER"),
                                "accountId", s(acct), "createdAt", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [2] 프로필
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s("PROFILE"),
                                "primaryEmail", s(email), "createdAt", n(now),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [3] 역참조: 계정 -> 외부 계정(비밀번호 없음)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s(EXT_PREFIX + sub),
                                "linkedAt", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [4] ACTIVE, devAiAccess 없음. 자격(Beta)은 별도 쓰기다.
                DynamoTransactions.put(accountStatusTable, Map.of(
                                "accountId", s(acct), "accountStatus", s("ACTIVE"),
                                "version", n(1), "updatedAt", n(now)),
                        "attribute_not_exists(#k)", Map.of("#k", "accountId"), Map.of()),
                // [5] 감사
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s(auditSk),
                                "action", s("GOOGLE_SIGNUP"), "at", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(items,
                SecureTokenGenerator.uuidV4().toString());
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> new Created(accountId);
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> new EmailInUse();
            case DynamoTransactions.ConditionFailed failed when failed.index() == 1 -> null;
            case DynamoTransactions.ConditionFailed failed ->
                    throw new AccountStatusStoreException("google registration collided", new IllegalStateException("index " + failed.index()));
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException("google registration kept conflicting", new IllegalStateException("conflict"));
        };
    }

    private Map<String, AttributeValue> get(String table, Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("google account read failed", failure);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
