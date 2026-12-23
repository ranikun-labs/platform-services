package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link AccountStatusStorePort}의 DynamoDB 구현(YOU-CORE 항목 3). 조건식 문자열과 Names/Values는
 * 여기서 만들고, {@link DynamoTransactions}가 1:1 검증을 한다.
 *
 * <p>{@code account-status}(PK accountId)와 {@code identity}(PK pk, SK sk) 두 테이블을 쓴다.
 * 차단 감사와 회수 표식은 identity 테이블에 있다. 조건 실패와 충돌은 "쓰지 않음"으로 보고, 장애는 예외로 보낸다.
 */
public class DynamoAccountStatusStoreAdapter implements AccountStatusStorePort {

    static final String ACCOUNT_ID = "accountId";
    static final String STATUS = "accountStatus";
    static final String VERSION = "version";
    static final String REVOKED_AFTER = "revokedAfter";
    static final String MCP_REVOKED_AFTER = "mcpRevokedAfter";
    static final String DEV_AI_ACCESS = "devAiAccess";
    /** 탈퇴 처리가 커밋된 서버 시각(epoch 초). 한 번만 쓰고 바꾸지 않는다(계약 부록 N.2). */
    static final String WITHDRAWN_AT = "withdrawnAt";
    static final String UPDATED_AT = "updatedAt";
    /** 마이크로초 보조 속성(RPL-565). 런타임이 초를 갱신하면 REMOVE해 역변환이 낡은 값을 쓰지 않게 한다. */
    static final String UPDATED_AT_MICROS = "updatedAtMicros";
    static final String PENDING_PREFIX = "REVOKE_PENDING#";
    static final String PENDING_SK = "REVOKE";
    static final String RESOLVED_AT = "resolvedAt";
    static final String CREATED_AT = "createdAt";
    static final String ACCOUNT_PREFIX = "ACCT#";

    private final DynamoDbClient dynamo;
    private final String accountStatusTable;
    private final String identityTable;
    private final Clock clock;
    private final DynamoTransactions transactions;

    public DynamoAccountStatusStoreAdapter(
            DynamoDbClient dynamo, String accountStatusTable, String identityTable, Clock clock) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.clock = Objects.requireNonNull(clock);
        this.transactions = new DynamoTransactions(dynamo, 0);
    }

    @Override
    public Optional<AccountStatusMirror> read(UUID accountId) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(accountStatusTable)
                    .key(Map.of(ACCOUNT_ID, s(accountId.toString())))
                    .consistentRead(true)
                    .build()).item();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status read failed", failure);
        }
        if (item == null || item.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new AccountStatusMirror(
                    AccountStatus.valueOf(item.get(STATUS).s()),
                    Long.parseLong(item.get(VERSION).n()),
                    optionalNumber(item, REVOKED_AFTER),
                    optionalNumber(item, MCP_REVOKED_AFTER),
                    optionalString(item, DEV_AI_ACCESS)));
        } catch (RuntimeException malformed) {
            // 알 수 없는 상태나 필수 속성 누락은 쓸 수 없는 데이터다. 저장소 실패로 보고 거부한다(fail-closed).
            throw new AccountStatusStoreException("account-status item is malformed", malformed);
        }
    }

    @Override
    public WriteResult transition(
            UUID accountId,
            AccountStatusMirror expected,
            AccountStatus next,
            long newVersion,
            long newRevokedAfter,
            long newMcpRevokedAfter,
            Audit audit
    ) {
        Map<String, AttributeValue> values = new HashMap<>();
        Map<String, String> names = Map.of(
                "#s", STATUS, "#v", VERSION, "#ra", REVOKED_AFTER, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT, "#um", UPDATED_AT_MICROS);
        values.put(":st", s(next.name()));
        values.put(":newV", n(newVersion));
        values.put(":ra", n(newRevokedAfter));
        values.put(":mra", n(newMcpRevokedAfter));
        values.put(":now", n(clock.instant().getEpochSecond()));
        values.put(":readV", n(expected.version()));
        String update = "REMOVE #um SET #s = :st, #v = :newV, #ra = :ra, #mra = :mra, #u = :now";
        String condition = "#v = :readV AND " + markerCondition("#ra", ":readRA", expected.revokedAfter(), values)
                + " AND " + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);

        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        update, condition, names, values),
                DynamoTransactions.put(identityTable, auditItem(accountId, audit), "attribute_not_exists(#pk)",
                        Map.of("#pk", "pk"), Map.of()));
        return toWriteResult(transactions.execute(items, SecureTokenGenerator.uuidV4().toString()));
    }

    @Override
    public WriteResult changeStatusByOperator(
            UUID accountId, AccountStatusMirror expected, AccountStatus next, long marker, long withdrawnAt, Audit audit) {
        Map<String, String> names = new HashMap<>(Map.of(
                "#s", STATUS, "#v", VERSION, "#ra", REVOKED_AFTER, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT,
                "#um", UPDATED_AT_MICROS));
        Map<String, AttributeValue> values = new HashMap<>(Map.of(
                ":next", s(next.name()), ":readS", s(expected.status().name()),
                ":newV", n(expected.version() + 1), ":readV", n(expected.version()),
                ":now", n(clock.instant().getEpochSecond())));
        String update = "REMOVE #um SET #s = :next, #v = :newV, #u = :now";
        String condition = "#s = :readS AND #v = :readV AND "
                + markerCondition("#ra", ":readRA", expected.revokedAfter(), values)
                + " AND " + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);
        if (next != AccountStatus.ACTIVE) {
            update += ", #ra = :ra, #mra = :mra";
            values.put(":ra", n(raised(expected.revokedAfter(), marker)));
            values.put(":mra", n(raised(expected.mcpRevokedAfter(), marker)));
        }
        if (next == AccountStatus.WITHDRAWN) {
            update += ", #d = :revoked, #w = :withdrawnAt";
            condition += " AND attribute_not_exists(#w)";
            names.put("#d", DEV_AI_ACCESS);
            names.put("#w", WITHDRAWN_AT);
            values.put(":revoked", s("REVOKED"));
            values.put(":withdrawnAt", n(withdrawnAt));
        }
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        update, condition, names, values),
                DynamoTransactions.put(identityTable, auditItem(accountId, audit), "attribute_not_exists(#pk)",
                        Map.of("#pk", "pk"), Map.of()),
                DynamoTransactions.check(identityTable, Map.of("pk", s(ACCOUNT_PREFIX + accountId), "sk", s("PROFILE")),
                        "attribute_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        DynamoTransactions.Outcome outcome = transactions.execute(items, SecureTokenGenerator.uuidV4().toString());
        return outcome instanceof DynamoTransactions.ConditionFailed failed && failed.index() == 2
                ? WriteResult.NOT_DEV_AI_ACCOUNT : toWriteResult(outcome);
    }

    private static long raised(Long current, long marker) {
        return current == null ? marker : Math.max(current, marker);
    }

    @Override
    public WriteResult revokeDevAi(UUID accountId, AccountStatusMirror expected, long newVersion, long newMcpRevokedAfter) {
        Map<String, AttributeValue> values = new HashMap<>();
        Map<String, String> names = Map.of("#d", DEV_AI_ACCESS, "#v", VERSION, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT,
                "#um", UPDATED_AT_MICROS);
        values.put(":revoked", s("REVOKED"));
        values.put(":newV", n(newVersion));
        values.put(":newMRA", n(newMcpRevokedAfter));
        values.put(":now", n(clock.instant().getEpochSecond()));
        values.put(":readV", n(expected.version()));
        String update = "REMOVE #um SET #d = :revoked, #v = :newV, #mra = :newMRA, #u = :now";
        String condition = "#v = :readV AND " + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(accountStatusTable)
                    .key(Map.of(ACCOUNT_ID, s(accountId.toString())))
                    .updateExpression(update)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                    .build());
            return WriteResult.COMMITTED;
        } catch (ConditionalCheckFailedException conflict) {
            return WriteResult.CONDITION_FAILED;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status revoke failed", failure);
        }
    }

    /**
     * 운영자 회수 한 Transact. 자격 값(GRANTED 또는 없음)·version·마커가 읽은 값과 같을 때만 REVOKED로 쓰고,
     * 같은 Transact에서 감사 기록을 남긴다. 회수 미완료 표식은 확인하지 않는다(회수는 부여를 막는 쪽이라 항상 허용한다).
     * 값이 없으면 Dev AI 가입 기록이 있는 계정만 쓴다. 인증 전에 회수해도 기록이 남아 이후 자동 부여를 막는다(RPL-446).
     */
    @Override
    public WriteResult revokeDevAiByOperator(UUID accountId, AccountStatusMirror expected, long newVersion,
                                             long newMcpRevokedAfter, Audit audit) {
        Objects.requireNonNull(audit);
        boolean empty = expected.devAiAccess() == null;
        Map<String, AttributeValue> values = new HashMap<>();
        Map<String, String> names = Map.of("#d", DEV_AI_ACCESS, "#v", VERSION, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT,
                "#um", UPDATED_AT_MICROS);
        if (!empty) {
            values.put(":granted", s("GRANTED"));
        }
        values.put(":revoked", s("REVOKED"));
        values.put(":newV", n(newVersion));
        values.put(":newMRA", n(newMcpRevokedAfter));
        values.put(":now", n(clock.instant().getEpochSecond()));
        values.put(":readV", n(expected.version()));
        String update = "REMOVE #um SET #d = :revoked, #v = :newV, #mra = :newMRA, #u = :now";
        String condition = (empty ? "attribute_not_exists(#d)" : "#d = :granted") + " AND #v = :readV AND "
                + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);
        List<TransactWriteItem> items = new ArrayList<>(List.of(
                DynamoTransactions.update(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        update, condition, names, values),
                DynamoTransactions.put(identityTable, auditItem(accountId, audit), "attribute_not_exists(#pk)",
                        Map.of("#pk", "pk"), Map.of())));
        if (empty) {
            items.add(DynamoTransactions.check(identityTable, Map.of("pk", s(ACCOUNT_PREFIX + accountId), "sk", s("PROFILE")),
                    "attribute_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        }
        return switch (transactions.execute(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> WriteResult.COMMITTED;
            case DynamoTransactions.ConditionFailed failed when failed.index() == 2 -> WriteResult.NOT_DEV_AI_ACCOUNT;
            // 계정 조건 실패(이미 회수됨·부여 없음·경합)와 충돌은 모두 "쓰지 않음"이다. 호출자가 다시 읽는다.
            case DynamoTransactions.ConditionFailed ignored -> WriteResult.CONDITION_FAILED;
            case DynamoTransactions.Conflict ignored -> WriteResult.CONDITION_FAILED;
        };
    }

    @Override
    public WriteResult grantDevAi(UUID accountId, long readVersion, long newVersion, GrantMode mode) {
        Objects.requireNonNull(mode);
        Map<String, AttributeValue> values = new HashMap<>();
        Map<String, String> names = Map.of("#d", DEV_AI_ACCESS, "#v", VERSION, "#s", STATUS, "#u", UPDATED_AT,
                "#um", UPDATED_AT_MICROS);
        values.put(":granted", s("GRANTED"));
        values.put(":newV", n(newVersion));
        values.put(":now", n(clock.instant().getEpochSecond()));
        values.put(":readV", n(readVersion));
        values.put(":active", s(AccountStatus.ACTIVE.name()));
        String update = "REMOVE #um SET #d = :granted, #v = :newV, #u = :now";
        // 자동 부여는 REVOKED를 되살리지 않는다(attribute_not_exists). 운영자 재부여는 REVOKED에서만 한다.
        String modeCondition;
        if (mode == GrantMode.AUTOMATIC) {
            modeCondition = "attribute_not_exists(#d)";
        } else {
            modeCondition = "#d = :revoked";
            values.put(":revoked", s("REVOKED"));
        }
        String condition = "#v = :readV AND #s = :active AND " + modeCondition;

        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        update, condition, names, values),
                pendingCheck(identityTable, accountId));
        return switch (transactions.execute(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> WriteResult.COMMITTED;
            // 인덱스 1은 회수 표식 확인이다. 계정 조건 실패(0)와 구분해 돌려준다.
            case DynamoTransactions.ConditionFailed failed when failed.index() == 1 -> WriteResult.PENDING_OPEN;
            case DynamoTransactions.ConditionFailed ignored -> WriteResult.CONDITION_FAILED;
            case DynamoTransactions.Conflict ignored -> WriteResult.CONDITION_FAILED;
        };
    }

    /**
     * 운영자 부여 한 번의 조건부 쓰기(DynamoDB 원장). 계정 항목의 version·ACTIVE를 읽은 값과 맞춘 뒤 devAiAccess=GRANTED로 바꾸고,
     * 회수 미완료 표식 확인과 감사 기록을 같은 Transact에 넣는다. 이미 GRANTED면 쓰지 않는다(조건 실패).
     * 결과: COMMITTED, CONDITION_FAILED(버전·상태 불일치, 경합 포함), PENDING_OPEN(회수 미완료 표식).
     */
    public WriteResult commitOperatorGrant(UUID accountId, long readVersion, long newVersion, Audit audit) {
        Objects.requireNonNull(audit);
        Map<String, String> names = Map.of("#d", DEV_AI_ACCESS, "#v", VERSION, "#s", STATUS, "#u", UPDATED_AT,
                "#um", UPDATED_AT_MICROS);
        Map<String, AttributeValue> values = Map.of(
                ":granted", s("GRANTED"),
                ":revoked", s("REVOKED"),
                ":newV", n(newVersion),
                ":now", n(clock.instant().getEpochSecond()),
                ":readV", n(readVersion),
                ":active", s(AccountStatus.ACTIVE.name()));
        String update = "REMOVE #um SET #d = :granted, #v = :newV, #u = :now";
        // 값이 없거나 REVOKED일 때만 쓴다. 이미 GRANTED이거나 알 수 없는 값이면 쓰지 않는다(fail-closed).
        String condition = "#v = :readV AND #s = :active AND (attribute_not_exists(#d) OR #d = :revoked)";
        Map<String, AttributeValue> auditItem = new HashMap<>();
        auditItem.put("pk", s(ACCOUNT_PREFIX + accountId));
        auditItem.put("sk", s(DynamoAuditKeys.sk(audit.at().getEpochSecond())));
        auditItem.put("action", s(audit.action()));
        auditItem.put("at", n(audit.at().getEpochSecond()));
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        update, condition, names, values),
                pendingCheck(identityTable, accountId),
                DynamoTransactions.put(identityTable, auditItem, "attribute_not_exists(#pk)",
                        Map.of("#pk", "pk"), Map.of()));
        return switch (transactions.execute(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> WriteResult.COMMITTED;
            case DynamoTransactions.ConditionFailed failed when failed.index() == 1 -> WriteResult.PENDING_OPEN;
            case DynamoTransactions.ConditionFailed ignored -> WriteResult.CONDITION_FAILED;
            case DynamoTransactions.Conflict ignored -> WriteResult.CONDITION_FAILED;
        };
    }

    @Override
    public void markRevokePending(UUID accountId) {
        Map<String, AttributeValue> key = pendingKey(accountId);
        Map<String, AttributeValue> item = new HashMap<>(key);
        item.put(CREATED_AT, n(clock.instant().getEpochSecond()));
        try {
            dynamo.putItem(PutItemRequest.builder()
                    .tableName(identityTable)
                    .item(item)
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(Map.of("#pk", "pk")))
                    .build());
            return;
        } catch (ConditionalCheckFailedException exists) {
            // 이미 항목이 있다. 미완료면 createdAt을 보존하고, 종결된 항목이면 다시 연다.
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("revoke pending write failed", failure);
        }
        Map<String, String> names = Map.of("#res", RESOLVED_AT, "#ca", CREATED_AT);
        Map<String, AttributeValue> values = Map.of(":now", n(clock.instant().getEpochSecond()));
        String update = "REMOVE #res SET #ca = :now";
        String condition = "attribute_exists(#res)";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable)
                    .key(key)
                    .updateExpression(update)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                    .build());
        } catch (ConditionalCheckFailedException stillOpen) {
            // 이미 미완료 표식이다. 그대로 둔다.
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("revoke pending reopen failed", failure);
        }
    }

    /**
     * 표식 종결을 한 Transact로 쓴다. [0] 계정 항목이 여전히 REVOKED이고 version = observedVersion인지 확인하고,
     * [1] 미완료 표식에 resolvedAt을 쓴다. 계정이 그 사이 바뀌었으면 표식을 닫지 않는다(KEPT_OPEN, 안전 방향).
     */
    @Override
    public ResolveOutcome resolveRevokePending(UUID accountId, long observedVersion) {
        Map<String, String> accountNames = Map.of("#d", DEV_AI_ACCESS, "#v", VERSION);
        Map<String, AttributeValue> accountValues = Map.of(":revoked", s("REVOKED"), ":obsV", n(observedVersion));
        Map<String, String> pendingNames = Map.of("#pk", "pk", "#res", RESOLVED_AT);
        Map<String, AttributeValue> pendingValues = Map.of(":now", n(clock.instant().getEpochSecond()));
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.check(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())),
                        "#d = :revoked AND #v = :obsV", accountNames, accountValues),
                DynamoTransactions.update(identityTable, pendingKey(accountId),
                        "SET #res = :now", "attribute_exists(#pk) AND attribute_not_exists(#res)",
                        pendingNames, pendingValues));
        return switch (transactions.execute(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> ResolveOutcome.RESOLVED;
            // 인덱스 0: 계정이 REVOKED·observedVersion에서 벗어남 → 표식을 열어 둔다.
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> ResolveOutcome.KEPT_OPEN;
            // 인덱스 1: 표식이 없거나 이미 종결됨 → 닫을 것이 없다.
            case DynamoTransactions.ConditionFailed ignored -> ResolveOutcome.ALREADY_CLOSED;
            // 충돌은 판정하지 않는다. 열어 둔다(fail-safe).
            case DynamoTransactions.Conflict ignored -> ResolveOutcome.KEPT_OPEN;
        };
    }


    /** 미완료 회수 표식이 없어야 한다(종결된 항목은 허용). 운영자 부여와 이메일 인증 자동 부여가 같은 조건을 쓴다. */
    static TransactWriteItem pendingCheck(String identityTable, UUID accountId) {
        return DynamoTransactions.check(identityTable, pendingKey(accountId),
                "attribute_not_exists(#pk) OR attribute_exists(#res)",
                Map.of("#pk", "pk", "#res", RESOLVED_AT), Map.of());
    }

    private static Map<String, AttributeValue> pendingKey(UUID accountId) {
        return Map.of("pk", s(PENDING_PREFIX + accountId), "sk", s(PENDING_SK));
    }

    private static WriteResult toWriteResult(DynamoTransactions.Outcome outcome) {
        // 조건 실패(계정 항목 또는 표식)와 TransactionConflict는 모두 "쓰지 않음"이다. 부여는 fail-closed다.
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> WriteResult.COMMITTED;
            case DynamoTransactions.ConditionFailed ignored -> WriteResult.CONDITION_FAILED;
            case DynamoTransactions.Conflict ignored -> WriteResult.CONDITION_FAILED;
        };
    }

    /**
     * 감사 항목(identity 테이블). 키·action·at은 모든 쓰기가 같은 형식이고, actor·reason은 운영자 경로가 값을 줄 때만 붙인다.
     * 식별자(sk의 끝)는 무작위다. 같은 요청의 재시도는 ClientRequestToken으로 한 번만 반영된다.
     */
    private Map<String, AttributeValue> auditItem(UUID accountId, Audit audit) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s(ACCOUNT_PREFIX + accountId));
        item.put("sk", s(DynamoAuditKeys.sk(audit.at().getEpochSecond())));
        item.put("action", s(audit.action()));
        item.put("at", n(audit.at().getEpochSecond()));
        if (audit.actor() != null) {
            item.put("actor", s(audit.actor()));
        }
        if (audit.reason() != null) {
            item.put("reason", s(audit.reason()));
        }
        return item;
    }

    /** 기대값이 없으면 attribute_not_exists, 있으면 같은 값이어야 한다. */
    private static String markerCondition(String name, String placeholder, Long expected, Map<String, AttributeValue> values) {
        if (expected == null) {
            return "attribute_not_exists(" + name + ")";
        }
        values.put(placeholder, n(expected));
        return "(attribute_not_exists(" + name + ") OR " + name + " = " + placeholder + ")";
    }

    private static String optionalString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static Long optionalNumber(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : Long.parseLong(value.n());
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
