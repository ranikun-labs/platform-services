package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link PasswordResetStore}의 DynamoDB 구현. identity 테이블에 쓰는 행:
 * <ul>
 *   <li>{@code ACCT#<id>} / {@code PWRESETCODE}: 코드(해시만), 만료, 시도 횟수, 사용 시각</li>
 *   <li>{@code EMAIL#<색인>} / {@code PWRESETATTEMPTS}, {@code PWRESETSENDS}, {@code PWRESETGAP}: 이메일별 시도, 하루 발송, 발송 간격</li>
 *   <li>{@code MAILLIMIT#PWRESET} / {@code DAY#<UTC 날짜>}: 재설정 메일의 하루 전체 수</li>
 * </ul>
 * 모든 행에 기간이 끝난 뒤의 {@code ttl}을 둔다. ttl은 정리에만 쓴다.
 */
public class DynamoPasswordResetStore implements PasswordResetStore {

    static final String CODE_SK = "PWRESETCODE";
    static final String ATTEMPT_SK = "PWRESETATTEMPTS";
    static final String SEND_SK = "PWRESETSENDS";
    static final String GAP_SK = "PWRESETGAP";
    static final String DAILY_PK = "MAILLIMIT#PWRESET";

    /** 부록 P.4의 이메일별 값. */
    static final int EMAIL_ATTEMPT_LIMIT = 20;
    static final int EMAIL_SEND_LIMIT = 5;
    static final long EMAIL_WINDOW_SECONDS = 86_400;
    static final long SEND_GAP_SECONDS = 60;
    /** 버전이나 마커 경합 때 다시 읽어 시도하는 횟수. */
    static final int MAX_CHANGE_ATTEMPTS = 3;

    private static final long CLEANUP_MARGIN_SECONDS = 86_400;
    private static final int CREDENTIAL_INDEX = 1;
    private static final int STATUS_INDEX = 2;
    private static final int AUDIT_INDEX = 5;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final EmailIndexKeyer emailKeyer;
    private final long clockSkewSeconds;
    private final DynamoTransactions transactions;
    private final DynamoEmailWindowCounter attempts;
    private final DynamoEmailWindowCounter sends;
    private final DynamoEmailWindowCounter gap;

    /** @param clockSkewSeconds 폐기 마커를 앞당겨 쓰는 서버 시계 오차(O-2) */
    public DynamoPasswordResetStore(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                    EmailIndexKeyer emailKeyer, long clockSkewSeconds, long conflictRetryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.clockSkewSeconds = clockSkewSeconds;
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
        this.attempts = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, ATTEMPT_SK);
        this.sends = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, SEND_SK);
        this.gap = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, GAP_SK);
    }

    @Override
    public void requireAvailable() {
        UUID nobody = UUID.randomUUID();
        status(nobody);
        readCode(nobody);
        reserveCodeAttempt(nobody, 1, Instant.EPOCH);
    }

    @Override
    public Optional<Account> activeOwner(String normalizedEmail) {
        Map<String, AttributeValue> lock = identity(emailPk(normalizedEmail), "OWNER");
        if (!lock.containsKey("verifiedAt")) {
            return Optional.empty();
        }
        UUID accountId = UUID.fromString(text(lock, "accountId"));
        Map<String, AttributeValue> status = status(accountId);
        if (!"ACTIVE".equals(textOrNull(status, DynamoAccountStatusStoreAdapter.STATUS))) {
            return Optional.empty();
        }
        // 메일은 계정에 저장된 이메일로만 보낸다. 이메일 잠금과 맞지 않으면 대상으로 보지 않는다.
        if (!normalizedEmail.equals(textOrNull(identity(acct(accountId), "PROFILE"), "primaryEmail"))) {
            return Optional.empty();
        }
        // Dev AI 자격 기록이 없고 Finance 자격 항목만 있는 계정은 부록 P의 범위가 아니다(P.3). 항목의 state는 보지 않는다.
        if (!status.containsKey(DynamoAccountStatusStoreAdapter.DEV_AI_ACCESS)
                && !identity(acct(accountId), DynamoFinanceEnrollmentAdapter.ENTITLEMENT_SK).isEmpty()) {
            return Optional.empty();
        }
        Map<String, AttributeValue> credential = credential(accountId);
        return Optional.of(new Account(accountId, normalizedEmail, credential.isEmpty() ? null : text(credential, "loginId")));
    }

    @Override
    public Optional<Code> readCode(UUID accountId) {
        Map<String, AttributeValue> row = identity(acct(accountId), CODE_SK);
        return row.isEmpty() ? Optional.empty() : Optional.of(code(row));
    }

    private static Code code(Map<String, AttributeValue> row) {
        return new Code(text(row, "codeHash"), number(row, "expiresAt"), Math.toIntExact(number(row, "attempts")),
                row.containsKey("consumedAt"));
    }

    @Override
    public boolean replaceCode(UUID accountId, Code previous, Code next, Instant now) {
        String condition = "attribute_not_exists(#pk)";
        Map<String, String> names = Map.of("#pk", "pk");
        Map<String, AttributeValue> values = Map.of();
        if (previous != null) {
            condition = "#h = :hash AND #a = :attempts AND "
                    + (previous.consumed() ? "attribute_exists(#c)" : "attribute_not_exists(#c)");
            names = Map.of("#h", "codeHash", "#a", "attempts", "#c", "consumedAt");
            values = Map.of(":hash", s(previous.hash()), ":attempts", n(previous.attempts()));
        }
        return put(Map.of("pk", s(acct(accountId)), "sk", s(CODE_SK),
                "codeHash", s(next.hash()), "issuedAt", n(now.getEpochSecond()), "expiresAt", n(next.expiresAt()),
                "attempts", n(next.attempts()), "ttl", n(next.expiresAt() + CLEANUP_MARGIN_SECONDS)), condition, names, values);
    }

    @Override
    public Optional<Code> reserveCodeAttempt(UUID accountId, int maxAttempts, Instant now) {
        return update(Map.of("pk", s(acct(accountId)), "sk", s(CODE_SK)),
                "SET #a = #a + :one",
                "attribute_exists(#pk) AND attribute_not_exists(#c) AND #a < :max AND #exp > :now",
                Map.of("#pk", "pk", "#a", "attempts", "#c", "consumedAt", "#exp", "expiresAt"),
                Map.of(":one", n(1), ":max", n(maxAttempts), ":now", n(now.getEpochSecond())))
                .map(DynamoPasswordResetStore::code);
    }

    @Override
    public boolean reserveEmailAttempt(String normalizedEmail, Instant now) {
        return attempts.reserve(normalizedEmail, now.getEpochSecond(), EMAIL_ATTEMPT_LIMIT, EMAIL_WINDOW_SECONDS);
    }

    @Override
    public boolean reserveEmailSend(String normalizedEmail, Instant now) {
        long at = now.getEpochSecond();
        return gap.reserve(normalizedEmail, at, 1, SEND_GAP_SECONDS)
                && sends.reserve(normalizedEmail, at, EMAIL_SEND_LIMIT, EMAIL_WINDOW_SECONDS);
    }

    @Override
    public Optional<Integer> reserveDailyMail(int limit, Instant now) {
        LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        long dayEnd = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
        return update(Map.of("pk", s(DAILY_PK), "sk", s("DAY#" + day)),
                "ADD #c :one SET #ttl = :ttl",
                "attribute_not_exists(#c) OR #c < :max",
                Map.of("#c", "sendCount", "#ttl", "ttl"),
                Map.of(":one", n(1), ":max", n(limit), ":ttl", n(dayEnd + CLEANUP_MARGIN_SECONDS)))
                .map(row -> Math.toIntExact(number(row, "sendCount")));
    }

    @Override
    public Optional<Long> changePassword(Change change) {
        for (int attempt = 0; attempt < MAX_CHANGE_ATTEMPTS; attempt++) {
            UUID accountId = change.account().accountId();
            Map<String, AttributeValue> status = status(accountId);
            Map<String, AttributeValue> credential = credential(accountId);
            if (!"ACTIVE".equals(textOrNull(status, DynamoAccountStatusStoreAdapter.STATUS)) || credential.isEmpty()) {
                return Optional.empty();
            }
            long now = change.now().getEpochSecond();
            long revokedAfter = raised(status, DynamoAccountStatusStoreAdapter.REVOKED_AFTER, now);
            long mcpRevokedAfter = raised(status, DynamoAccountStatusStoreAdapter.MCP_REVOKED_AFTER, now);
            var outcome = transactions.executeWithRetry(
                    changeItems(change, status, credential, revokedAfter, mcpRevokedAfter), SecureTokenGenerator.uuidV4().toString());
            switch (outcome) {
                // 로그인은 마커보다 뒤인 초에만 열린다. 같은 초는 거부되므로 1초를 더한다.
                case DynamoTransactions.Committed ignored -> {
                    return Optional.of(Math.max(revokedAfter, mcpRevokedAfter) - now + 1);
                }
                case DynamoTransactions.ConditionFailed failed
                        when failed.index() == CREDENTIAL_INDEX || failed.index() == STATUS_INDEX -> {
                    // 읽은 뒤 버전이나 마커가 바뀌었다. 다시 읽어 조건을 새로 확인한다.
                }
                case DynamoTransactions.ConditionFailed failed when failed.index() == AUDIT_INDEX ->
                        throw new AccountStatusStoreException("password change audit key collided", null);
                case DynamoTransactions.ConditionFailed ignored -> {
                    return Optional.empty();
                }
                case DynamoTransactions.Conflict ignored ->
                        throw new AccountStatusStoreException("password change kept conflicting", null);
            }
        }
        throw new AccountStatusStoreException("password change kept racing with account changes", null);
    }

    private long raised(Map<String, AttributeValue> status, String marker, long now) {
        long target = now + clockSkewSeconds;
        return status.containsKey(marker) ? Math.max(number(status, marker), target) : target;
    }

    /** 부록 P.5의 표와 같은 순서다. */
    private List<TransactWriteItem> changeItems(Change change, Map<String, AttributeValue> status,
                                                Map<String, AttributeValue> credential, long revokedAfter, long mcpRevokedAfter) {
        String acct = acct(change.account().accountId());
        AttributeValue now = n(change.now().getEpochSecond());
        long credentialVersion = credential.containsKey(DynamoCredentialAdapter.VERSION)
                ? number(credential, DynamoCredentialAdapter.VERSION) : 0;
        long statusVersion = number(status, DynamoAccountStatusStoreAdapter.VERSION);

        Map<String, AttributeValue> statusValues = new HashMap<>(Map.of(
                ":active", s("ACTIVE"), ":version", n(statusVersion), ":next", n(statusVersion + 1), ":now", now,
                ":revoked", n(revokedAfter), ":mcpRevoked", n(mcpRevokedAfter)));
        String statusCondition = "#s = :active AND #v = :version AND "
                + unchanged(status, DynamoAccountStatusStoreAdapter.REVOKED_AFTER, "#ra", ":readRa", statusValues) + " AND "
                + unchanged(status, DynamoAccountStatusStoreAdapter.MCP_REVOKED_AFTER, "#mra", ":readMra", statusValues);

        return List.of(
                DynamoTransactions.update(identityTable, Map.of("pk", s(acct), "sk", s(CODE_SK)),
                        "SET #c = :now",
                        "attribute_exists(#pk) AND attribute_not_exists(#c) AND #h = :hash AND #exp > :now AND #a <= :max",
                        Map.of("#pk", "pk", "#c", "consumedAt", "#h", "codeHash", "#exp", "expiresAt", "#a", "attempts"),
                        Map.of(":now", now, ":hash", s(change.codeHash()), ":max", n(change.maxAttempts()))),
                DynamoTransactions.update(identityTable, Map.of("pk", s(acct), "sk", s(DynamoCredentialAdapter.CREDENTIAL_SK)),
                        "SET #p = :password, #cv = :next, #at = :now",
                        "attribute_exists(#pk) AND " + DynamoCredentialAdapter.versionCondition(credentialVersion),
                        Map.of("#pk", "pk", "#p", "passwordHash", "#cv", DynamoCredentialAdapter.VERSION, "#at", "passwordChangedAt"),
                        Map.of(":password", s(change.passwordHash()), ":cv", n(credentialVersion),
                                ":next", n(credentialVersion + 1), ":now", now)),
                DynamoTransactions.update(accountStatusTable, Map.of("accountId", s(change.account().accountId().toString())),
                        "REMOVE #um SET #ra = :revoked, #mra = :mcpRevoked, #v = :next, #u = :now", statusCondition,
                        Map.of("#s", DynamoAccountStatusStoreAdapter.STATUS, "#v", DynamoAccountStatusStoreAdapter.VERSION,
                                "#ra", DynamoAccountStatusStoreAdapter.REVOKED_AFTER,
                                "#mra", DynamoAccountStatusStoreAdapter.MCP_REVOKED_AFTER,
                                "#u", DynamoAccountStatusStoreAdapter.UPDATED_AT,
                                "#um", DynamoAccountStatusStoreAdapter.UPDATED_AT_MICROS),
                        statusValues),
                DynamoTransactions.check(identityTable, Map.of("pk", s(emailPk(change.account().email())), "sk", s("OWNER")),
                        "#a = :account AND attribute_exists(#va)", Map.of("#a", "accountId", "#va", "verifiedAt"),
                        Map.of(":account", s(change.account().accountId().toString()))),
                // 로그인 실패 행은 있을 수도 없을 수도 있다. 어느 쪽이든 0으로 만들므로 조건이 없다.
                TransactWriteItem.builder().update(update -> update.tableName(identityTable)
                        .key(Map.of("pk", s(acct), "sk", s(DynamoCredentialAdapter.FAILURE_SK)))
                        .updateExpression("SET #fc = :zero, #lu = :zero, #ttl = :ttl")
                        .expressionAttributeNames(Map.of("#fc", "failCount", "#lu", "lockedUntil", "#ttl", "ttl"))
                        .expressionAttributeValues(Map.of(":zero", n(0),
                                ":ttl", n(change.now().getEpochSecond() + DynamoCredentialAdapter.FAILURE_ROW_TTL_SECONDS)))).build(),
                DynamoTransactions.put(identityTable, auditItem(acct, "DEV_AI_PASSWORD_CHANGED", change.now()),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
    }

    /** 마커가 읽은 값 그대로인지 본다. */
    private static String unchanged(Map<String, AttributeValue> status, String marker, String name, String placeholder,
                                    Map<String, AttributeValue> values) {
        if (!status.containsKey(marker)) {
            return "attribute_not_exists(" + name + ")";
        }
        values.put(placeholder, status.get(marker));
        return name + " = " + placeholder;
    }

    @Override
    public void audit(UUID accountId, AuditEvent event, Instant now) {
        put(auditItem(acct(accountId), event.name(), now), "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of());
    }

    /** 부록 P.8: 사건, 계정(키), 시각, 결과만 남긴다. */
    private static Map<String, AttributeValue> auditItem(String acct, String action, Instant now) {
        String result = AuditEvent.DEV_AI_PASSWORD_RESET_LOCKED.name().equals(action) ? "REFUSED" : "SUCCESS";
        return Map.of("pk", s(acct), "sk", s(DynamoAuditKeys.sk(now.getEpochSecond())),
                "action", s(action), "at", n(now.getEpochSecond()), "result", s(result));
    }

    private boolean put(Map<String, AttributeValue> item, String condition, Map<String, String> names,
                        Map<String, AttributeValue> values) {
        DynamoTransactions.requireMatchingPlaceholders(names, values, condition);
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(item).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values)).build());
            return true;
        } catch (ConditionalCheckFailedException changed) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("password reset write failed", failure);
        }
    }

    /** 조건이 맞으면 갱신 뒤의 행, 아니면 빈 값이다. */
    private Optional<Map<String, AttributeValue>> update(Map<String, AttributeValue> key, String update, String condition,
                                                         Map<String, String> names, Map<String, AttributeValue> values) {
        DynamoTransactions.requireMatchingPlaceholders(names, values, update, condition);
        try {
            return Optional.of(dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable).key(key)
                    .updateExpression(update).conditionExpression(condition)
                    .expressionAttributeNames(names).expressionAttributeValues(values)
                    .returnValues(ReturnValue.ALL_NEW).build()).attributes());
        } catch (ConditionalCheckFailedException refused) {
            return Optional.empty();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("password reset write failed", failure);
        }
    }

    private Map<String, AttributeValue> credential(UUID accountId) {
        return identity(acct(accountId), DynamoCredentialAdapter.CREDENTIAL_SK);
    }

    private Map<String, AttributeValue> status(UUID accountId) {
        return get(accountStatusTable, Map.of("accountId", s(accountId.toString())));
    }

    private Map<String, AttributeValue> identity(String pk, String sk) {
        return get(identityTable, Map.of("pk", s(pk), "sk", s(sk)));
    }

    private Map<String, AttributeValue> get(String table, Map<String, AttributeValue> key) {
        try {
            return dynamo.getItem(GetItemRequest.builder().tableName(table).key(key).consistentRead(true).build()).item();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("password reset read failed", failure);
        }
    }

    private String emailPk(String normalizedEmail) {
        return "EMAIL#" + emailKeyer.indexKey(normalizedEmail);
    }

    private static String acct(UUID accountId) {
        return "ACCT#" + accountId;
    }

    private static String text(Map<String, AttributeValue> row, String name) {
        String value = textOrNull(row, name);
        if (value == null) {
            throw new AccountStatusStoreException("password reset row is missing " + name, null);
        }
        return value;
    }

    private static String textOrNull(Map<String, AttributeValue> row, String name) {
        AttributeValue value = row.get(name);
        return value == null ? null : value.s();
    }

    private static long number(Map<String, AttributeValue> row, String name) {
        AttributeValue value = row.get(name);
        try {
            return Long.parseLong(value == null ? null : value.n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException("password reset row has a malformed " + name, null);
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
