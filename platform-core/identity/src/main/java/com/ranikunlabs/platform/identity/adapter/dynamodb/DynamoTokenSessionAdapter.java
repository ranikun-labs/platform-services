package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.CredentialCheckpoint;
import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.RefreshSessionGoneException;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link TokenSessionPort}의 DynamoDB 구현(RPL-563, RPL-559 T-03·T-06). 일반 경로 refresh 세션의 저장·회전·회수를
 * Aurora 없이 처리한다. JPA 구현({@code TokenSessionJpaAdapter})과 같은 판정을 한다.
 *
 * <p>JPA 구현의 의미를 그대로 옮긴다: 계정당 세션은 최대 1개이고(로그인이 기존 세션을 교체), 회전은 옛 토큰을 무효로 하며,
 * 회수한 세션은 없는 세션과 같다. 이 포트는 재사용 감지(family 폐기)를 하지 않는다. 그것은 Dev AI 경로({@link DynamoRefreshTokenAdapter})의
 * 규칙이고 일반 경로의 기존 JPA 동작에는 없다. Access JWT는 이 포트가 무효화하지 않는다(Gateway 블랙리스트가 맡는다).
 *
 * <p>키 설계(identity 테이블, 원문 토큰은 저장하지 않고 SHA-256 hex만 쓴다).
 * <ul>
 *   <li>세션 항목: {@code pk = "GSESS#" + accountId}, {@code sk = "SESSION"}. 현재 토큰 해시·만료 시각을 가진다. 계정당 1행이라
 *       "계정당 1세션"이 키로 강제된다.</li>
 *   <li>토큰 역참조 항목: {@code pk = "GSESS_TOKEN#" + hash}, {@code sk = "TOKEN"}. 토큰에서 계정을 찾는 용도다. 삭제하지 않고 TTL로
 *       정리한다. 유효 여부는 역참조 존재가 아니라 세션 항목의 현재 해시와의 일치로만 판정한다(옛 토큰·회수된 토큰은 일치하지 않는다).</li>
 * </ul>
 *
 * <p>원자성.
 * <ul>
 *   <li>교체(로그인)는 TransactWriteItems 1회다: 계정 상태 ACTIVE와 폐기 시각 확인, 비밀번호 로그인이면 자격증명 버전 확인, 세션 항목 조건부 쓰기(읽은 옛 해시와 같을 때만),
 *       새 역참조 쓰기. 차단이 먼저 커밋되면 상태 조건이 실패해 세션이 생기지 않는다(JPA의 행 잠금과 같은 효과).</li>
 *   <li>회전은 TransactWriteItems 1회다: 세션 항목을 "현재 해시 = 제시된 해시"일 때만 새 해시로 갱신(compare-and-swap)하고 새 역참조를
 *       쓴다. 동시 회전의 패자와 이미 회전·회수된 토큰은 조건 실패로 {@link RefreshSessionGoneException}이다.</li>
 *   <li>회수는 세션 항목 조건부 UpdateItem 1회다: 현재 해시를 지우고 {@code revokedAt}을 쓴다. 로그아웃·차단 모두 이 경로다.
 *       Identity 역할에는 DeleteItem이 없으므로(계약 §17.3) 행은 TTL이 정리한다. 다음 로그인은 해시가 없을 때만 새로 쓴다.</li>
 * </ul>
 *
 * <p>폐기 시각(계약 §3.5). 세션 항목은 로그인 시각 {@code createdAt}(초)을 가지며 회전해도 바뀌지 않는다. 계정의
 * {@code revokedAfter}가 로그인 시각 이상이면(같은 초 포함) 찾기는 빈 값, 회전은 실패다. 회전은 계정 ACTIVE와 이 비교를 같은
 * 트랜잭션의 조건으로 확인하므로, 읽은 뒤에 끝난 폐기·차단도 회전을 막는다. 로그인 시각이 없는 행은 비교할 수 없어 회수된
 * 세션처럼 다룬다(다시 로그인하면 새 행이 된다).
 *
 * <p>트랜잭션 충돌은 같은 요청으로 최대 3회 다시 보낸다. 그 뒤에도 실패하거나 SDK 실패면 {@link TokenSessionStoreException}이다(fail-closed).
 */
public class DynamoTokenSessionAdapter implements TokenSessionPort {

    static final String PK = "pk";
    static final String SK = "sk";
    static final String SESSION_PREFIX = "GSESS#";
    static final String SESSION_SK = "SESSION";
    static final String TOKEN_PREFIX = "GSESS_TOKEN#";
    static final String TOKEN_SK = "TOKEN";

    static final String TOKEN_HASH = "tokenHash";
    static final String ACCOUNT_ID = "accountId";
    static final String EXPIRES_AT = "expiresAt";
    static final String CREATED_AT = "createdAt";
    static final String UPDATED_AT = "updatedAt";
    static final String REVOKED_AT = "revokedAt";
    static final String SCHEMA_VERSION = "schemaVersion";
    static final String TTL = "ttl";
    static final long CURRENT_SCHEMA_VERSION = 1;

    /** 만료 뒤 정리 여유(초). 판정에는 쓰지 않는다. */
    private static final long TTL_GRACE_SECONDS = 86_400;
    /** 교체 경합에서 다시 읽는 상한. 마지막 로그인이 이긴다. */
    private static final int MAX_REPLACE_ATTEMPTS = 3;
    /** 로그인 저장 트랜잭션에서 자격증명 버전 확인의 자리. */
    private static final int CREDENTIAL_INDEX = 3;
    private static final String ROTATION_TARGET_GONE = "Refresh session rotation target is no longer available";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final DynamoTransactions transactions;

    public DynamoTokenSessionAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, Clock clock, long retryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.transactions = new DynamoTransactions(dynamo, retryDelayMillis);
    }

    @Override
    public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
        replace(accountId, newToken, expiresAt, null);
    }

    /** @param checkpoint 비밀번호 로그인이 확인 전에 읽은 자격증명. 비밀번호를 쓰지 않는 로그인은 null */
    private void replace(UUID accountId, String newToken, OffsetDateTime expiresAt, CredentialCheckpoint checkpoint) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(newToken);
        Objects.requireNonNull(expiresAt);
        String newHash = hash(newToken);
        // 로그인 시각은 한 번만 정한다. 경합으로 다시 시도해도 그 사이의 폐기보다 늦어지지 않는다.
        long createdAt = nowSeconds();
        for (int attempt = 1; attempt <= MAX_REPLACE_ATTEMPTS; attempt++) {
            Map<String, AttributeValue> current = readSession(accountId);
            List<TransactWriteItem> items = new ArrayList<>(List.of(
                    // [0] 계정이 ACTIVE이고 폐기 시각이 지났을 때만. 차단과 로그인 경합에서 차단 뒤 세션이 생기지 않게 하고,
                    //     갱신할 수 없는 세션을 로그인 성공으로 답하지 않는다.
                    loginStillValid(accountId, createdAt),
                    // [1] 읽은 상태 그대로일 때만 교체한다. 그 사이 다른 로그인·회전이 있었으면 다시 읽는다.
                    sessionPut(accountId, newHash, expiresAt, createdAt, current),
                    // [2] 토큰 역참조. 같은 토큰을 다시 쓰는 것은 같은 계정이므로 무조건 쓴다.
                    tokenPut(accountId, newHash, expiresAt)));
            if (checkpoint != null) {
                // [3] 비밀번호를 확인하기 전에 읽은 자격증명 버전 그대로일 때만.
                items.add(credentialUnchanged(checkpoint));
            }
            switch (run(items)) {
                case DynamoTransactions.Committed ignored -> {
                    return;
                }
                case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> throw statusRefusal(accountId);
                case DynamoTransactions.ConditionFailed failed when failed.index() == CREDENTIAL_INDEX ->
                        throw new InvalidCredentialsException();
                case DynamoTransactions.ConditionFailed failed -> {
                    // 인덱스 1: 경합. 다시 읽고 시도한다.
                }
                case DynamoTransactions.Conflict ignored ->
                        throw new TokenSessionStoreException("session replace conflicted");
            }
        }
        throw new TokenSessionStoreException("session replace lost the race too many times");
    }

    @Override
    public void replaceForPasswordLogin(
            UUID accountId, String newToken, OffsetDateTime expiresAt, CredentialCheckpoint checkpoint) {
        Objects.requireNonNull(checkpoint);
        if (!accountId.equals(checkpoint.accountId())) {
            // 확인 전에 읽은 자격증명이 이 계정의 것이 아니다. 무엇을 확인했는지 알 수 없으므로 거절한다.
            throw new InvalidCredentialsException();
        }
        replace(accountId, newToken, expiresAt, checkpoint);
    }

    @Override
    public Optional<RefreshSession> findByToken(String rawToken) {
        Objects.requireNonNull(rawToken);
        String hash = hash(rawToken);
        Map<String, AttributeValue> reference = getItem(tokenKey(hash));
        if (reference == null) {
            return Optional.empty();
        }
        UUID accountId = uuid(reference, ACCOUNT_ID);
        Map<String, AttributeValue> session = readSession(accountId);
        if (session == null || revoked(session) || !hash.equals(str(session, TOKEN_HASH))) {
            // 세션이 없거나 회수됐거나 이미 다른 토큰으로 회전·교체됐다.
            return Optional.empty();
        }
        if (!session.containsKey(CREATED_AT) || revokedSinceLogin(accountId, num(session, CREATED_AT))) {
            return Optional.empty();
        }
        return Optional.of(new RefreshSession(rawToken, accountId, expiresAt(session)));
    }

    @Override
    public void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt) {
        Objects.requireNonNull(session);
        Objects.requireNonNull(newToken);
        Objects.requireNonNull(newExpiresAt);
        UUID accountId = session.accountId();
        String oldHash = hash(session.tokenValue());
        String newHash = hash(newToken);
        Map<String, AttributeValue> current = readSession(accountId);
        if (current == null || revoked(current) || !current.containsKey(CREATED_AT)) {
            throw new RefreshSessionGoneException(ROTATION_TARGET_GONE);
        }
        long createdAt = num(current, CREATED_AT);
        DynamoTransactions.Outcome outcome = run(List.of(
                // [0] compare-and-swap: 현재 해시가 제시된 해시이고 로그인 시각이 읽은 값일 때만 바꾼다. 로그인 시각은 쓰지 않는다.
                DynamoTransactions.update(identityTable, sessionKey(accountId),
                        "SET #th = :new, #ea = :exp, #ua = :now, #ttl = :ttl",
                        "attribute_exists(#pk) AND #th = :old AND #ca = :ca",
                        Map.of("#pk", PK, "#th", TOKEN_HASH, "#ca", CREATED_AT, "#ea", EXPIRES_AT, "#ua", UPDATED_AT, "#ttl", TTL),
                        Map.of(":old", s(oldHash), ":ca", n(createdAt), ":new", s(newHash), ":exp", s(instant(newExpiresAt)),
                                ":now", n(nowSeconds()), ":ttl", n(ttl(newExpiresAt)))),
                tokenPut(accountId, newHash, newExpiresAt),
                // [2] 읽은 뒤에 끝난 폐기·차단도 막는다.
                loginStillValid(accountId, createdAt)));
        switch (outcome) {
            case DynamoTransactions.Committed ignored -> { }
            case DynamoTransactions.ConditionFailed ignored -> throw new RefreshSessionGoneException(ROTATION_TARGET_GONE);
            case DynamoTransactions.Conflict ignored -> throw new TokenSessionStoreException("session rotation conflicted");
        }
    }

    @Override
    public void deleteForAccount(UUID accountId) {
        Objects.requireNonNull(accountId);
        revoke(accountId, "attribute_exists(#pk)", Map.of("#pk", PK), Map.of());
    }

    @Override
    public void delete(RefreshSession session) {
        Objects.requireNonNull(session);
        revoke(session.accountId(), "#th = :hash", Map.of(), Map.of(":hash", s(hash(session.tokenValue()))));
    }

    /** 조건이 맞을 때만 회수한다. 세션이 없거나 이미 회전·회수됐으면 할 일이 없다(JPA의 "있으면 지운다"와 같다). */
    private void revoke(UUID accountId, String condition, Map<String, String> names, Map<String, AttributeValue> values) {
        Map<String, String> allNames = new HashMap<>(names);
        allNames.putAll(Map.of("#th", TOKEN_HASH, "#ra", REVOKED_AT, "#ua", UPDATED_AT, "#sv", SCHEMA_VERSION, "#ttl", TTL));
        Map<String, AttributeValue> allValues = new HashMap<>(values);
        long now = nowSeconds();
        allValues.putAll(Map.of(":now", n(now), ":sv", n(CURRENT_SCHEMA_VERSION), ":ttl", n(now + TTL_GRACE_SECONDS)));
        try {
            dynamo.updateItem(UpdateItemRequest.builder().tableName(identityTable).key(sessionKey(accountId))
                    .updateExpression("REMOVE #th SET #ra = :now, #ua = :now, #sv = :sv, #ttl = :ttl")
                    .conditionExpression(condition)
                    .expressionAttributeNames(allNames)
                    .expressionAttributeValues(allValues)
                    .build());
        } catch (ConditionalCheckFailedException nothingToRevoke) {
            // 회수할 세션이 없다.
        } catch (SdkException failure) {
            throw new TokenSessionStoreException("session revoke failed", failure);
        }
    }

    /** 회수한 행은 해시가 없고 회수 시각이 있다. 회수 시각 없이 해시만 없는 행은 손상이므로 여기에 들지 않는다. */
    private static boolean revoked(Map<String, AttributeValue> session) {
        return session.containsKey(REVOKED_AT) && !session.containsKey(TOKEN_HASH);
    }

    /** 계정이 ACTIVE이고 폐기 시각이 로그인 시각보다 과거(또는 없음)다. 엄격 부등호라 같은 초의 폐기는 거부한다. */
    private TransactWriteItem loginStillValid(UUID accountId, long createdAt) {
        return DynamoTransactions.check(accountStatusTable,
                Map.of(ACCOUNT_ID, s(accountId.toString())),
                "#s = :active AND (attribute_not_exists(#rv) OR #rv < :ca)",
                Map.of("#s", "accountStatus", "#rv", DynamoAccountStatusStoreAdapter.REVOKED_AFTER),
                Map.of(":active", s("ACTIVE"), ":ca", n(createdAt)));
    }

    /** 자격증명 행이 있고 버전이 읽은 값과 같다. 버전이 없는 행은 0으로 본다. */
    private TransactWriteItem credentialUnchanged(CredentialCheckpoint checkpoint) {
        String sameVersion = checkpoint.version() == 0 ? "(attribute_not_exists(#cv) OR #cv = :cv)" : "#cv = :cv";
        return DynamoTransactions.check(identityTable,
                Map.of(PK, s("ACCT#" + checkpoint.accountId()), SK, s(DynamoCredentialCheckpointReader.CREDENTIAL_SK)),
                "attribute_exists(#pk) AND " + sameVersion,
                Map.of("#pk", PK, "#cv", DynamoCredentialCheckpointReader.VERSION),
                Map.of(":cv", n(checkpoint.version())));
    }

    /** 계정의 폐기 시각이 로그인 시각 이상인지. 계정 상태 자체는 호출자와 회전 조건이 판정한다. */
    private boolean revokedSinceLogin(UUID accountId, long createdAt) {
        Map<String, AttributeValue> status = getItemFrom(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())));
        return status != null && status.containsKey(DynamoAccountStatusStoreAdapter.REVOKED_AFTER)
                && num(status, DynamoAccountStatusStoreAdapter.REVOKED_AFTER) >= createdAt;
    }

    private RuntimeException statusRefusal(UUID accountId) {
        Map<String, AttributeValue> row = getItemFrom(accountStatusTable, Map.of(ACCOUNT_ID, s(accountId.toString())));
        // 같은 거절을 자격 증명 검사와 같은 응답으로 내려, 경로에 따라 응답이 달라지지 않게 한다.
        return row == null ? new IdentityAccountNotFoundException() : new InvalidCredentialsException();
    }

    private TransactWriteItem sessionPut(UUID accountId, String hash, OffsetDateTime expiresAt, long createdAt,
                                         Map<String, AttributeValue> current) {
        Map<String, AttributeValue> item = Map.of(
                PK, s(SESSION_PREFIX + accountId), SK, s(SESSION_SK),
                ACCOUNT_ID, s(accountId.toString()),
                TOKEN_HASH, s(hash),
                EXPIRES_AT, s(instant(expiresAt)),
                CREATED_AT, n(createdAt),
                UPDATED_AT, n(nowSeconds()),
                SCHEMA_VERSION, n(CURRENT_SCHEMA_VERSION),
                TTL, n(ttl(expiresAt)));
        if (current == null) {
            return DynamoTransactions.put(identityTable, item, "attribute_not_exists(#pk)", Map.of("#pk", PK), Map.of());
        }
        if (revoked(current)) {
            // 회수된 자리에 새 세션을 쓴다. 그 사이 다른 로그인이 먼저 썼으면 해시가 있어 실패하고 다시 읽는다.
            return DynamoTransactions.put(identityTable, item, "attribute_not_exists(#th)", Map.of("#th", TOKEN_HASH), Map.of());
        }
        return DynamoTransactions.put(identityTable, item, "#th = :old", Map.of("#th", TOKEN_HASH),
                Map.of(":old", current.get(TOKEN_HASH)));
    }

    /** 토큰 역참조 쓰기. 조건 없음: 같은 토큰은 같은 계정의 것이다(계정 ID가 토큰에 들어 있다). */
    private TransactWriteItem tokenPut(UUID accountId, String hash, OffsetDateTime expiresAt) {
        return TransactWriteItem.builder().put(Put.builder()
                .tableName(identityTable)
                .item(Map.of(PK, s(TOKEN_PREFIX + hash), SK, s(TOKEN_SK),
                        ACCOUNT_ID, s(accountId.toString()),
                        SCHEMA_VERSION, n(CURRENT_SCHEMA_VERSION),
                        TTL, n(ttl(expiresAt))))
                .build()).build();
    }

    private DynamoTransactions.Outcome run(List<TransactWriteItem> items) {
        try {
            // 같은 ClientRequestToken으로 충돌만 재시도한다(멱등).
            return transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString());
        } catch (AccountStatusStoreException failure) {
            throw new TokenSessionStoreException("session transaction failed", failure);
        }
    }

    private Map<String, AttributeValue> readSession(UUID accountId) {
        Map<String, AttributeValue> row = getItem(sessionKey(accountId));
        if (row != null) {
            long version = num(row, SCHEMA_VERSION);
            if (version < 1 || version > CURRENT_SCHEMA_VERSION) {
                throw new TokenSessionStoreException("unsupported session row schemaVersion");
            }
            if (revoked(row)) {
                return row;
            }
            // 해시가 없거나 비어 있으면 비교할 수 없다. NPE 대신 fail-closed로 끝낸다.
            AttributeValue hash = row.get(TOKEN_HASH);
            if (hash == null || hash.s() == null || hash.s().isBlank()) {
                throw new TokenSessionStoreException("session row tokenHash is missing or blank");
            }
        }
        return row;
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        return getItemFrom(identityTable, key);
    }

    private Map<String, AttributeValue> getItemFrom(String table, Map<String, AttributeValue> key) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table).key(key).consistentRead(true).build()).item();
            return item == null || item.isEmpty() ? null : item;
        } catch (SdkException failure) {
            throw new TokenSessionStoreException("session read failed", failure);
        }
    }

    private static Map<String, AttributeValue> sessionKey(UUID accountId) {
        return Map.of(PK, s(SESSION_PREFIX + accountId), SK, s(SESSION_SK));
    }

    private static Map<String, AttributeValue> tokenKey(String hash) {
        return Map.of(PK, s(TOKEN_PREFIX + hash), SK, s(TOKEN_SK));
    }

    /** 원문 토큰 대신 SHA-256 hex를 키로 쓴다. 저장소에 원문이 남지 않는다. */
    static String hash(String rawToken) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }

    private long nowSeconds() {
        return clock.instant().getEpochSecond();
    }

    private static long ttl(OffsetDateTime expiresAt) {
        return expiresAt.toEpochSecond() + TTL_GRACE_SECONDS;
    }

    private static String instant(OffsetDateTime value) {
        return value.toInstant().toString();
    }

    private static OffsetDateTime expiresAt(Map<String, AttributeValue> item) {
        try {
            return OffsetDateTime.ofInstant(Instant.parse(str(item, EXPIRES_AT)), ZoneOffset.UTC);
        } catch (RuntimeException malformed) {
            throw new TokenSessionStoreException("session row expiry is malformed", malformed);
        }
    }

    private static String str(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw new TokenSessionStoreException("session row attribute is missing: " + name);
        }
        return value.s();
    }

    private static UUID uuid(Map<String, AttributeValue> item, String name) {
        try {
            return UUID.fromString(str(item, name));
        } catch (IllegalArgumentException malformed) {
            throw new TokenSessionStoreException("session row account id is malformed", malformed);
        }
    }

    private static long num(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.n() == null) {
            throw new TokenSessionStoreException("session row attribute is missing: " + name);
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException malformed) {
            throw new TokenSessionStoreException("session row attribute is not a number: " + name, malformed);
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
