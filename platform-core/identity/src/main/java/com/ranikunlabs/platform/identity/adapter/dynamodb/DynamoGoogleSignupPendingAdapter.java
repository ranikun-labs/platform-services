package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Google 가입·재동의 대기(부록 O.3). 키: {@code pk = GSIGNUP#<sha256(쿠키 원문)>}, {@code sk = PENDING}. identity 테이블만 쓴다.
 *
 * <p>유효 여부는 {@code expiresAt}으로만 판정하고 {@code ttl}은 정리에만 쓴다. 소비는 조건부 갱신이며 그때 sub와 이메일을 지운다.
 * 행 삭제(DeleteItem)는 쓰지 않는다. 신규 가입의 소비는 가입 트랜잭션({@link DynamoGoogleAccountAdapter})이 {@link #consume}으로 한다.
 */
public class DynamoGoogleSignupPendingAdapter implements GoogleSignupPendingPort {

    static final String PREFIX = "GSIGNUP#";
    static final String SORT = "PENDING";
    private static final int MAX_ATTEMPTS = 3;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final DynamoTransactions transactions;

    public DynamoGoogleSignupPendingAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                            long conflictRetryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    /** 대기 1회 소비. 종류가 맞고, 소비 전이고, 만료 전이어야 한다. */
    static TransactWriteItem consume(String identityTable, String cookieHash, Kind kind, long now) {
        return DynamoTransactions.update(identityTable, key(cookieHash),
                "REMOVE #sub, #em SET #c = :now",
                "attribute_exists(#pk) AND attribute_not_exists(#c) AND #exp > :now AND #k = :k",
                Map.of("#pk", "pk", "#sub", "sub", "#em", "email", "#c", "consumedAt", "#exp", "expiresAt", "#k", "kind"),
                Map.of(":now", n(now), ":k", s(kind.name())));
    }

    @Override
    public void save(String cookieHash, Pending pending) {
        Map<String, AttributeValue> item = new HashMap<>(key(cookieHash));
        item.put("kind", s(pending.kind().name()));
        put(item, "sub", pending.sub());
        put(item, "email", pending.email());
        put(item, "accountId", pending.accountId() == null ? null : pending.accountId().toString());
        put(item, "consentClientId", pending.consentClientId());
        put(item, "interactionUid", pending.interactionUid());
        put(item, "bindingHash", pending.bindingHash());
        put(item, "scope", pending.scope());
        item.put("authenticatedAt", n(pending.authenticatedAt()));
        item.put("expiresAt", n(pending.expiresAt()));
        item.put("ttl", n(pending.expiresAt()));
        putNew(item, "google signup pending write failed");
    }

    @Override
    public Optional<Pending> find(String cookieHash, long now) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder().tableName(identityTable).key(key(cookieHash)).consistentRead(true).build()).item();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("google signup pending read failed", failure);
        }
        if (item == null || item.isEmpty() || item.containsKey("consumedAt")) {
            return Optional.empty();
        }
        try {
            long expiresAt = Long.parseLong(item.get("expiresAt").n());
            if (expiresAt <= now) {
                return Optional.empty();
            }
            String accountId = text(item, "accountId");
            return Optional.of(new Pending(Kind.valueOf(item.get("kind").s()), text(item, "sub"), text(item, "email"),
                    accountId == null ? null : UUID.fromString(accountId),
                    text(item, "consentClientId"), text(item, "interactionUid"), text(item, "bindingHash"), text(item, "scope"),
                    Long.parseLong(item.get("authenticatedAt").n()), expiresAt));
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("google signup pending row is malformed", malformed);
        }
    }

    @Override
    public Reagreement confirmReagreement(String cookieHash, UUID accountId, long authenticatedAt, TermsConsent consent, String entry,
                                          long now) {
        var consents = new DynamoTermsConsent(dynamo, identityTable);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            List<TransactWriteItem> items = new ArrayList<>(List.of(
                    // [0] 대기 소비
                    consume(identityTable, cookieHash, Kind.REAGREEMENT, now),
                    // [1] 이용할 수 있는 계정이고, 이 인증 뒤에 폐기되지 않았다
                    DynamoRefreshTokenAdapter.usableSince(accountStatusTable, accountId, authenticatedAt),
                    // [2] 회수 진행 표식이 없다
                    DynamoAccountStatusStoreAdapter.pendingCheck(identityTable, accountId)));
            boolean recorded = !consents.find(consent.product(), accountId, List.of(consent.termsVersion())).isEmpty();
            if (!recorded) {
                // [3] 동의 기록, [4] 감사
                items.add(DynamoTermsConsent.put(identityTable, accountId, consent));
                items.add(DynamoTransactions.put(identityTable,
                        DynamoGoogleAccountAdapter.auditItem(accountId, "DEV_AI_TERMS_REAGREED", entry, "SUCCESS", null, now),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
            }
            switch (transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString())) {
                case DynamoTransactions.Committed ignored -> {
                    return Reagreement.DONE;
                }
                case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> {
                    return Reagreement.EXPIRED;
                }
                case DynamoTransactions.ConditionFailed failed when failed.index() <= 2 -> {
                    return Reagreement.NOT_GRANTED;
                }
                case DynamoTransactions.ConditionFailed failed when failed.index() == 3 -> {
                    // 다른 탭이 같은 버전에 먼저 동의했다. 다시 읽고 기록 없이 끝낸다.
                }
                default -> throw new AccountStatusStoreException("terms reagreement write failed", new IllegalStateException("not committed"));
            }
        }
        throw new AccountStatusStoreException("terms reagreement kept conflicting", new IllegalStateException("conflict"));
    }

    @Override
    public void recordDisconnectAccess(UUID accountId, String entry, long now) {
        putNew(DynamoGoogleAccountAdapter.auditItem(accountId, "DEV_AI_DISCONNECT_ACCESS_ISSUED", entry, "SUCCESS", null, now),
                "disconnect access audit write failed");
    }

    private void putNew(Map<String, AttributeValue> item, String failureMessage) {
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(item)
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(Map.of("#pk", "pk")).build());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException(failureMessage, failure);
        }
    }

    private static Map<String, AttributeValue> key(String cookieHash) {
        return Map.of("pk", s(PREFIX + cookieHash), "sk", s(SORT));
    }

    private static void put(Map<String, AttributeValue> item, String name, String value) {
        if (value != null) {
            item.put(name, s(value));
        }
    }

    private static String text(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
