package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore;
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
 * {@link EmailVerificationStore}의 DynamoDB 구현. 코드 행: pk {@code ACCT#<id>}, sk {@code EMAILCODE}
 * (codeHash·issuedAt·expiresAt·attempts·consumedAt). 원문 코드는 저장하지 않는다.
 *
 * <p>확인 Transact 항목 순서(고정): [0] 코드 소비 [1] account-status INACTIVE→ACTIVE(version+1, Open Beta 자격)
 * [2] EMAIL# 잠금 verifiedAt [3] 감사 [4] 회수 미완료 표식 없음 확인(자격을 줄 때만) [마지막] 가입 표식 비우기(표식으로 확인할 때만).
 * 하나라도 조건이 어긋나면 전부 쓰지 않는다.
 *
 * <p>가입 표식(RPL-673)은 해시와 만료 시각을 속성째 지우고, 값이 없는 행은 {@code ttl}로 정리한다. 이 역할에는 DeleteItem 권한이 없다.
 *
 * <p>Open Beta(RPL-446, 2026-12-22 Owner 결정): 인증 완료와 같은 갱신에서 {@code devAiAccess=GRANTED}를 쓴다.
 * 값이 이미 있거나(REVOKED·알 수 없는 값) 회수 미완료 표식이 열려 있으면 인증만 완료하고 자격은 그대로 둔다.
 * 읽은 뒤 계정 상태·자격·표식이 바뀌면([1]·[4] 조건 실패) 전체가 취소된다. 같은 요청에서 다시 읽어 1회만 재판정한다.
 * 조건을 빼고 다시 쓰지 않으며 시도 횟수도 다시 올리지 않는다. 재판정까지 경합하면 저장소 장애와 같은 예외로 끝낸다(코드 미소비).
 */
public class DynamoEmailVerificationAdapter implements EmailVerificationStore {

    static final String CODE_SK = "EMAILCODE";
    /** 감사 항목의 {@code reason}. 운영자 부여(action=DEV_AI_GRANT)와 구분되는 자동 부여 표시다. */
    static final String AUTO_GRANT_REASON = "OPEN_BETA_AUTO_GRANT";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final EmailIndexKeyer emailKeyer;
    private final DynamoTransactions transactions;
    private final DynamoRevokePendingAdapter revokePending;
    private final DynamoEmailWindowCounter emailAttempts;

    public DynamoEmailVerificationAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, Clock clock, EmailIndexKeyer emailKeyer) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.transactions = new DynamoTransactions(dynamo, 0);
        this.revokePending = new DynamoRevokePendingAdapter(dynamo, identityTable);
        this.emailAttempts = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, EMAIL_ATTEMPT_SK);
    }

    @Override
    public Optional<PendingCode> read(UUID accountId) {
        Map<String, AttributeValue> item = get(identityTable, Map.of("pk", s("ACCT#" + accountId), "sk", s(CODE_SK)));
        if (item.isEmpty() || item.containsKey("consumedAt")) {
            return Optional.empty();
        }
        try {
            return Optional.of(new PendingCode(item.get("codeHash").s(), Long.parseLong(item.get("expiresAt").n()),
                    Integer.parseInt(item.get("attempts").n()), Long.parseLong(item.get("issuedAt").n()),
                    item.get("lastAttemptAt") == null ? 0L : Long.parseLong(item.get("lastAttemptAt").n())));
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("email code row is malformed", malformed);
        }
    }

    @Override
    public Optional<SignupMarker> readSignupMarker(UUID accountId) {
        Map<String, AttributeValue> item = get(identityTable, markerKey(accountId));
        AttributeValue hash = item.get(DynamoAccountRegistrationAdapter.MARKER_HASH);
        AttributeValue expiresAt = item.get(DynamoAccountRegistrationAdapter.MARKER_EXPIRES_AT);
        if (hash == null || hash.s() == null || expiresAt == null || expiresAt.n() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new SignupMarker(hash.s(), Long.parseLong(expiresAt.n())));
        } catch (NumberFormatException malformed) {
            return Optional.empty();
        }
    }

    private static Map<String, AttributeValue> markerKey(UUID accountId) {
        return Map.of("pk", s("ACCT#" + accountId), "sk", s(DynamoAccountRegistrationAdapter.SIGNUP_MARKER_SK));
    }

    @Override
    public boolean issue(UUID accountId, String codeHash, long issuedAt, long expiresAt, int expectedAttempts, int writtenAttempts,
                         long lastAttemptAt, Long previousIssuedAt) {
        Map<String, String> names;
        Map<String, AttributeValue> values;
        String condition;
        if (previousIssuedAt == null) {
            names = Map.of("#pk", "pk");
            values = Map.of();
            condition = "attribute_not_exists(#pk)";
        } else {
            names = Map.of("#pk", "pk", "#a", "attempts", "#ia", "issuedAt");
            values = Map.of(":carried", n(expectedAttempts), ":prev", n(previousIssuedAt));
            condition = "attribute_exists(#pk) AND #a = :carried AND #ia = :prev";
        }
        DynamoTransactions.requireMatchingPlaceholders(names, values, condition, condition);
        try {
            Map<String, AttributeValue> row = new java.util.HashMap<>(Map.of(
                    "pk", s("ACCT#" + accountId), "sk", s(CODE_SK),
                    "codeHash", s(codeHash), "issuedAt", n(issuedAt), "expiresAt", n(expiresAt),
                    "attempts", n(writtenAttempts), "ttl", n(expiresAt + 86_400)));
            if (lastAttemptAt > 0) {
                row.put("lastAttemptAt", n(lastAttemptAt));
            }
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(row)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values)).build());
            return true;
        } catch (ConditionalCheckFailedException raced) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email code write failed", failure);
        }
    }

    @Override
    public boolean reserveAttempt(UUID accountId, int maxAttempts, long now) {
        Map<String, String> names = Map.of("#a", "attempts", "#pk", "pk", "#c", "consumedAt", "#exp", "expiresAt", "#la", "lastAttemptAt");
        Map<String, AttributeValue> values = Map.of(":one", n(1), ":max", n(maxAttempts), ":now", n(now));
        // lastAttemptAt은 임시 제한(상한 도달 뒤 일정 시간)의 시작점이다. 상한에 닿은 뒤에는 더 쓰이지 않아 제한 시간이 늘어나지 않는다.
        String update = "SET #a = #a + :one, #la = :now";
        String condition = "attribute_exists(#pk) AND attribute_not_exists(#c) AND #a < :max AND #exp > :now";
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s("ACCT#" + accountId), "sk", s(CODE_SK)))
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values)).build());
            return true;
        } catch (ConditionalCheckFailedException refused) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email code attempt write failed", failure);
        }
    }

    /** 이메일 단위 확인 실패 총량 행의 sk. 같은 pk의 OWNER 잠금 행과 달라 잠금 인수 판정에 영향이 없다. */
    static final String EMAIL_ATTEMPT_SK = "CODEATTEMPTS";

    @Override
    public boolean emailAttemptsExhausted(String email, long now, int limit, long windowSeconds) {
        return emailAttempts.exhausted(email, now, limit, windowSeconds);
    }

    @Override
    public boolean reserveEmailAttempt(String email, long now, int limit, long windowSeconds) {
        return emailAttempts.reserve(email, now, limit, windowSeconds);
    }

    private static final int STATUS_INDEX = 1;
    private static final int REVOKE_PENDING_INDEX = 4;

    @Override
    public ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts, String markerHash) {
        return tryConfirm(accountId, codeHash, maxAttempts, markerHash)
                .or(() -> tryConfirm(accountId, codeHash, maxAttempts, markerHash))
                .orElseThrow(() -> new AccountStatusStoreException(
                        "email verification kept racing with account changes", new IllegalStateException("race")));
    }

    /** 한 번 읽고 판정해 쓴다. 읽은 뒤 계정 상태·자격·회수 표식이 바뀌어 취소됐으면 빈 값이다(아무것도 쓰지 않음). */
    private Optional<ConfirmResult> tryConfirm(UUID accountId, String codeHash, int maxAttempts, String markerHash) {
        Map<String, AttributeValue> profile = get(identityTable, Map.of("pk", s("ACCT#" + accountId), "sk", s("PROFILE")));
        Map<String, AttributeValue> status = get(accountStatusTable, Map.of("accountId", s(accountId.toString())));
        if (profile.isEmpty() || status.isEmpty() || profile.get("primaryEmail") == null
                || status.get("version") == null || status.get("version").n() == null
                || !s("INACTIVE").equals(status.get("accountStatus"))) {
            return Optional.of(ConfirmResult.REJECTED);
        }
        long readVersion;
        try {
            readVersion = Long.parseLong(status.get("version").n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException("account-status version is malformed", malformed);
        }
        String emailPk = "EMAIL#" + emailKeyer.indexKey(profile.get("primaryEmail").s());
        long now = clock.instant().getEpochSecond();
        String acct = accountId.toString();
        boolean grant = !status.containsKey(DynamoAccountStatusStoreAdapter.DEV_AI_ACCESS) && !revokePending.isOpen(accountId);

        Map<String, String> statusNames = new HashMap<>(Map.of("#s", "accountStatus", "#v", "version", "#u", "updatedAt"));
        Map<String, AttributeValue> statusValues = new HashMap<>(Map.of(
                ":active", s("ACTIVE"), ":inactive", s("INACTIVE"), ":newV", n(readVersion + 1),
                ":readV", n(readVersion), ":now", n(now)));
        String statusUpdate = "SET #s = :active, #v = :newV, #u = :now";
        String statusCondition = "#v = :readV AND #s = :inactive";
        Map<String, AttributeValue> audit = new HashMap<>(Map.of(
                "pk", s("ACCT#" + acct), "sk", s("AUDIT#" + now + "#" + SecureTokenGenerator.uuidV4()),
                "action", s("EMAIL_VERIFIED"), "at", n(now)));
        if (grant) {
            statusNames.put("#d", DynamoAccountStatusStoreAdapter.DEV_AI_ACCESS);
            statusValues.put(":granted", s("GRANTED"));
            statusUpdate += ", #d = :granted";
            statusCondition += " AND attribute_not_exists(#d)";
            audit.put("reason", s(AUTO_GRANT_REASON));
        }

        List<TransactWriteItem> items = new ArrayList<>(List.of(
                DynamoTransactions.update(identityTable, Map.of("pk", s("ACCT#" + acct), "sk", s(CODE_SK)),
                        "SET #c = :now",
                        "attribute_exists(#pk) AND attribute_not_exists(#c) AND #h = :hash AND #exp > :now AND #att <= :max",
                        Map.of("#pk", "pk", "#c", "consumedAt", "#h", "codeHash", "#exp", "expiresAt", "#att", "attempts"),
                        Map.of(":now", n(now), ":hash", s(codeHash), ":max", n(maxAttempts))),
                DynamoTransactions.update(accountStatusTable, Map.of("accountId", s(acct)),
                        statusUpdate, statusCondition, statusNames, statusValues),
                DynamoTransactions.update(identityTable, Map.of("pk", s(emailPk), "sk", s("OWNER")),
                        "SET #va = :now",
                        "#a = :acct AND attribute_not_exists(#va)",
                        Map.of("#a", "accountId", "#va", "verifiedAt"),
                        Map.of(":now", n(now), ":acct", s(acct))),
                DynamoTransactions.put(identityTable, audit,
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of())));
        if (grant) {
            items.add(DynamoAccountStatusStoreAdapter.pendingCheck(identityTable, accountId));
        }
        if (markerHash != null) {
            items.add(DynamoTransactions.update(identityTable, markerKey(accountId),
                    "REMOVE #mh, #me SET #ttl = :now",
                    "#mh = :marker AND #me > :now",
                    Map.of("#mh", DynamoAccountRegistrationAdapter.MARKER_HASH, "#me", DynamoAccountRegistrationAdapter.MARKER_EXPIRES_AT,
                            "#ttl", "ttl"),
                    Map.of(":marker", s(markerHash), ":now", n(now))));
        }
        return switch (transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> Optional.of(ConfirmResult.CONFIRMED);
            case DynamoTransactions.ConditionFailed failed
                    when failed.index() == STATUS_INDEX || grant && failed.index() == REVOKE_PENDING_INDEX -> Optional.empty();
            // 코드(소비·만료·불일치·횟수)나 이메일 잠금, 감사 키, 가입 표식이 맞지 않았다. 다시 판정하지 않는다.
            case DynamoTransactions.ConditionFailed ignored -> Optional.of(ConfirmResult.REJECTED);
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException("email verification kept conflicting", new IllegalStateException("conflict"));
        };
    }

    private Map<String, AttributeValue> get(String table, Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table).key(key).consistentRead(true).build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("email verification read failed", failure);
        }
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
