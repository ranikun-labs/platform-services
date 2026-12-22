package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshTokenLifetime;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link RefreshFamilyPort}의 DynamoDB 구현(계약 §4.1~§4.5, Owner D7).
 *
 * <p>키 공간(identity 테이블): refresh 토큰 행은 {@code pk = "RT#" + SHA-256(원문)}, {@code sk = "TOKEN"}이고,
 * family 행은 {@code pk = "ACCT#" + accountId}, {@code sk = "RFAM#" + familyId}다. 원문은 저장하지 않는다.
 * MCP refresh(OAuth Lambda)의 키 공간은 따로 있고 이 코드는 건드리지 않는다.
 *
 * <p>MCP 전용 예외인 RevokedChain·revokeRequested는 이 어댑터에 적용하지 않는다. 회수 판정은 계정 마커
 * (revokedAfter, mcpRevokedAfter, devAiAccess)와 family 폐기 기록만 쓴다. 시험에서 이 점을 확인한다.
 *
 * <p>판정 규칙.
 * <ul>
 *   <li>회전은 TransactWriteItems 1회다. 옛 토큰 소비 조건, 새 토큰 Put, family 조건, 계정 상태 조건, 회수 표식 조건을
 *       한 트랜잭션에 넣는다. 실패 원인은 CancellationReasons 인덱스로만 판정한다.</li>
 *   <li>소비 조건 실패(재사용)와 제시 시점에 이미 소비된 토큰은 family를 폐기한다. 동시 요청의 패자도 같은 경로를 탄다.</li>
 *   <li>만료는 저장된 시각과 주입된 Clock으로만 판정한다. TTL 속성은 정리용이고 판정에 쓰지 않는다.</li>
 *   <li>SDK 실패·타임아웃은 503({@link RotationResult.Unavailable})이고 폐기하지 않는다. 응답을 잃은 커밋은 다음 제시 때
 *       재사용으로 드러나 family가 폐기된다(grace 없음).</li>
 *   <li>행이 없거나 schemaVersion이 이 코드보다 크거나 값을 해석할 수 없으면 fail-closed다.</li>
 * </ul>
 *
 * <p>충돌 재시도: {@code TransactionConflict}는 같은 요청(같은 ClientRequestToken)을 다시 보내기 전에 옛 토큰을
 * ConsistentRead로 다시 읽는다. 최대 3회 재조회하고, 그 뒤에도 충돌이면 503이다.
 */
public class DynamoRefreshTokenAdapter implements RefreshFamilyPort {

    static final String PK = "pk";
    static final String SK = "sk";
    static final String RT_PREFIX = "RT#";
    static final String TOKEN_SK = "TOKEN";
    static final String ACCOUNT_PREFIX = "ACCT#";
    static final String FAMILY_PREFIX = "RFAM#";
    static final String PENDING_PREFIX = "REVOKE_PENDING#";
    static final String PENDING_SK = "REVOKE";

    static final String ACCOUNT_ID = "accountId";
    static final String FAMILY_ID = "familyId";
    static final String ISSUED_AT = "issuedAt";
    static final String EXPIRES_AT = "expiresAt";
    static final String FAMILY_CREATED_AT = "familyCreatedAt";
    static final String CREATED_AT = "createdAt";
    /** 로그인 증거(부록 M.3). family를 만들 때만 쓰고 회전은 바꾸지 않는다. 증거가 없으면 속성도 없다(createdAt으로 대신하지 않는다). */
    static final String AUTHENTICATED_AT = "authenticatedAt";
    static final String LOGIN_INTERACTION = "loginInteractionUid";
    static final String LOGIN_METHOD = "loginMethod";
    static final String LOGIN_REF = "loginRef";
    static final String LOGIN_COMPLETED_AT = "loginCompletedAt";
    static final String ABSOLUTE_EXPIRES_AT = "absoluteExpiresAt";
    static final String REVOKED_AT = "revokedAt";
    static final String REVOKE_REASON = "revokeReason";
    static final String CONSUMED_AT = "consumedAt";
    static final String REPLACED_BY = "replacedBy";
    static final String SCHEMA_VERSION = "schemaVersion";
    static final String TTL = "ttl";

    /** 계약 T28의 재조회 상한과 같다. 재조회 뒤에도 충돌이면 503이다. */
    static final int MAX_CONFLICT_REREADS = DynamoTransactions.MAX_CONFLICT_ATTEMPTS;

    private static final Logger log = LoggerFactory.getLogger(DynamoRefreshTokenAdapter.class);
    private static final int ACCOUNT_REF_HEX_LENGTH = 32;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final DynamoTransactions transactions;
    private final long retryDelayMillis;
    private final long consumedRetentionSeconds;

    /** 소비 기록 TTL 여유는 0이다(Owner O-2 미확정). */
    public DynamoRefreshTokenAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, Clock clock, long retryDelayMillis) {
        this(dynamo, identityTable, accountStatusTable, clock, retryDelayMillis, Duration.ZERO);
    }

    /**
     * @param retryDelayMillis 충돌 재조회 사이 간격. 운영은 40ms다. 시험만 0을 쓴다.
     * @param consumedRetention 행 TTL을 절대 만료 뒤 얼마나 늦출지(정리 여유). 판정에는 쓰지 않는다. 음수는 거부한다.
     */
    public DynamoRefreshTokenAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, Clock clock,
            long retryDelayMillis, Duration consumedRetention) {
        if (retryDelayMillis < 0) {
            throw new IllegalArgumentException("retryDelayMillis must not be negative");
        }
        Objects.requireNonNull(consumedRetention);
        if (consumedRetention.isNegative()) {
            throw new IllegalArgumentException("consumedRetention must not be negative");
        }
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.transactions = new DynamoTransactions(dynamo, 0);
        this.retryDelayMillis = retryDelayMillis;
        this.consumedRetentionSeconds = consumedRetention.getSeconds();
    }

    @Override
    public OpenResult open(UUID accountId, RefreshMaterial initial, SessionOpening opening) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(initial);
        Objects.requireNonNull(opening);
        try {
            long now = nowSeconds();
            long absolute = now + RefreshTokenLifetime.ABSOLUTE.getSeconds();
            String familyId = SecureTokenGenerator.uuidV4().toString();
            Map<String, AttributeValue> family = new HashMap<>(Map.of(
                    PK, s(ACCOUNT_PREFIX + accountId), SK, s(FAMILY_PREFIX + familyId),
                    CREATED_AT, n(now), ABSOLUTE_EXPIRES_AT, n(absolute), SCHEMA_VERSION, n(RefreshTokenLifetime.SCHEMA_VERSION)));
            if (opening.login().authenticatedAt() != null) {
                family.put(AUTHENTICATED_AT, n(opening.login().authenticatedAt()));
            }
            if (opening.login().completedAt() != null) {
                family.put(LOGIN_COMPLETED_AT, n(opening.login().completedAt()));
            }
            putText(family, LOGIN_INTERACTION, opening.login().interactionUid());
            putText(family, LOGIN_METHOD, opening.login().method());
            putText(family, LOGIN_REF, opening.login().ref());
            List<TransactWriteItem> items = new ArrayList<>(List.of(
                    DynamoTransactions.put(identityTable, family, NOT_EXISTS_PK, NAMES_PK, Map.of()),
                    DynamoTransactions.put(identityTable,
                            tokenItem(initial, accountId, familyId, now, now, absolute),
                            NOT_EXISTS_PK, NAMES_PK, Map.of()),
                    accountStatusCheck(accountId, now),
                    pendingCheck(accountId)));
            if (opening.audit() != null) {
                // [4] 로그인 감사. 못 쓰면 세션도 열리지 않는다.
                items.add(DynamoTransactions.put(identityTable, DynamoGoogleAccountAdapter.auditItem(
                                accountId, opening.audit().action(), opening.audit().entry(), "SUCCESS", opening.audit().reason(), now),
                        NOT_EXISTS_PK, NAMES_PK, Map.of()));
            }
            // [마지막] 비밀번호 로그인: 확인할 때 읽은 자격증명 버전 그대로여야 한다(부록 P.5).
            int credentialIndex = opening.credentialVersion() == null ? -1 : items.size();
            if (credentialIndex >= 0) {
                items.add(credentialVersionCheck(accountId, opening.credentialVersion()));
            }

            String requestToken = SecureTokenGenerator.uuidV4().toString();
            DynamoTransactions.Outcome outcome = null;
            for (int attempt = 1; attempt <= MAX_CONFLICT_REREADS + 1; attempt++) {
                outcome = transactions.execute(items, requestToken);
                if (!(outcome instanceof DynamoTransactions.Conflict)) {
                    break;
                }
                pause();
            }
            return switch (outcome) {
                case DynamoTransactions.Committed ignored -> new OpenResult.Opened(familyId, absolute);
                case DynamoTransactions.ConditionFailed failed when failed.index() == credentialIndex ->
                        new OpenResult.AccountDenied();
                case DynamoTransactions.ConditionFailed failed -> switch (failed.index()) {
                    case 2 -> new OpenResult.AccountDenied();
                    case 3 -> new OpenResult.EntitlementDenied();
                    // 0·1: 무작위 키 충돌이다. 보안 사고가 아니므로 503이다.
                    default -> new OpenResult.Unavailable();
                };
                case DynamoTransactions.Conflict ignored -> new OpenResult.Unavailable();
            };
        } catch (AccountStatusStoreException | RefreshFamilyStoreException failure) {
            return new OpenResult.Unavailable();
        }
    }

    @Override
    public java.util.Optional<com.ranikunlabs.platform.identity.application.port.devai.FamilyRef> resolveFamily(RefreshMaterial presented) {
        Objects.requireNonNull(presented);
        Map<String, AttributeValue> token = readToken(presented.tokenHash());
        if (token == null) {
            return java.util.Optional.empty();
        }
        requireKnownSchema(token);
        return java.util.Optional.of(new com.ranikunlabs.platform.identity.application.port.devai.FamilyRef(
                uuid(token, ACCOUNT_ID), str(token, FAMILY_ID)));
    }

    @Override
    public RotationResult rotate(RefreshMaterial presented, RefreshMaterial next) {
        Objects.requireNonNull(presented);
        Objects.requireNonNull(next);
        try {
            Map<String, AttributeValue> token = readToken(presented.tokenHash());
            if (token == null) {
                return new RotationResult.Invalid();
            }
            requireKnownSchema(token);
            UUID accountId = uuid(token, ACCOUNT_ID);
            String familyId = str(token, FAMILY_ID);
            Map<String, AttributeValue> family = readFamily(accountId, familyId);
            if (family == null) {
                // 토큰 행은 있는데 family가 없다. 정합성 이상이므로 거부하고 경보 로그 1줄을 남긴다.
                log.warn("dev_ai_refresh_family_missing accountRef={}", accountRef(accountId));
                return new RotationResult.Invalid();
            }
            requireKnownSchema(family);
            if (token.containsKey(CONSUMED_AT)) {
                return reuse(accountId, familyId, AuditKind.REUSE);
            }

            long now = nowSeconds();
            long familyCreatedAt = num(family, CREATED_AT);
            long absolute = num(family, ABSOLUTE_EXPIRES_AT);
            if (family.containsKey(REVOKED_AT) || now >= absolute || now >= num(token, EXPIRES_AT)) {
                return new RotationResult.Invalid();
            }

            List<TransactWriteItem> items = List.of(
                    // [0] 옛 토큰 소비: 미소비일 때만.
                    DynamoTransactions.update(identityTable,
                            Map.of(PK, s(RT_PREFIX + presented.tokenHash()), SK, s(TOKEN_SK)),
                            "SET #c = :now, #rb = :next",
                            "attribute_exists(#pk) AND attribute_not_exists(#c)",
                            Map.of("#pk", PK, "#c", CONSUMED_AT, "#rb", REPLACED_BY),
                            Map.of(":now", n(now), ":next", s(next.tokenHash()))),
                    // [1] 새 토큰: 무작위 키이므로 충돌은 503이다.
                    DynamoTransactions.put(identityTable,
                            tokenItem(next, accountId, familyId, now, familyCreatedAt, absolute),
                            NOT_EXISTS_PK, NAMES_PK, Map.of()),
                    // [2] family가 아직 폐기되지 않았고 절대 만료 전이다.
                    DynamoTransactions.check(identityTable,
                            Map.of(PK, s(ACCOUNT_PREFIX + accountId), SK, s(FAMILY_PREFIX + familyId)),
                            "attribute_exists(#pk) AND attribute_not_exists(#ra) AND #abs > :now",
                            Map.of("#pk", PK, "#ra", REVOKED_AT, "#abs", ABSOLUTE_EXPIRES_AT),
                            Map.of(":now", n(now))),
                    // [3] 계정 상태와 회수 마커. 마커는 family 생성 시각보다 과거여야 한다(D6 마커 방식, Query 없음).
                    accountStatusCheck(accountId, familyCreatedAt),
                    // [4] 회수 표식이 미완료면 거부한다.
                    pendingCheck(accountId));

            return toRotationResult(rotateTransact(items, presented.tokenHash()), accountId, familyId, absolute,
                    loginOf(family));
        } catch (AccountStatusStoreException | RefreshFamilyStoreException failure) {
            return new RotationResult.Unavailable();
        }
    }

    /**
     * family를 폐기하고 감사 항목 1건을 같은 트랜잭션에 쓴다. 감사 항목은 사건 종류·familyId·시각만 담는다(토큰·해시 원문 없음).
     * 이미 폐기됐거나 family가 없으면 아무것도 쓰지 않고 성공으로 본다. 쓰기 실패·충돌은 예외다(503).
     */
    @Override
    public void revokeFamily(UUID accountId, String familyId, String reason) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(familyId);
        Objects.requireNonNull(reason);
        long now = nowSeconds();
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.update(identityTable,
                        Map.of(PK, s(ACCOUNT_PREFIX + accountId), SK, s(FAMILY_PREFIX + familyId)),
                        "SET #ra = :now, #rr = :reason",
                        "attribute_exists(#pk) AND attribute_not_exists(#ra)",
                        Map.of("#pk", PK, "#ra", REVOKED_AT, "#rr", REVOKE_REASON),
                        Map.of(":now", n(now), ":reason", s(reason))),
                DynamoTransactions.put(identityTable,
                        Map.of(PK, s(ACCOUNT_PREFIX + accountId),
                                SK, s("AUDIT#" + now + "#" + SecureTokenGenerator.uuidV4()),
                                "action", s(reason), "familyId", s(familyId), "at", n(now)),
                        NOT_EXISTS_PK, NAMES_PK, Map.of()));
        DynamoTransactions.Outcome outcome;
        try {
            outcome = transactions.execute(items, SecureTokenGenerator.uuidV4().toString());
        } catch (AccountStatusStoreException failure) {
            throw new RefreshFamilyStoreException("family revoke failed", failure);
        }
        switch (outcome) {
            case DynamoTransactions.Committed ignored -> { }
            // 인덱스 0: 이미 폐기됐거나 행이 없다. 폐기 상태라는 목표는 이미 충족됐으므로 감사를 쓰지 않는다.
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> { }
            case DynamoTransactions.ConditionFailed failed ->
                    throw new RefreshFamilyStoreException("family revoke rejected at index " + failed.index());
            case DynamoTransactions.Conflict ignored ->
                    throw new RefreshFamilyStoreException("family revoke conflicted");
        }
    }

    /** 재사용 탐지 경로. family를 폐기하고 성공해야만 Reused다. 폐기가 실패하면 503이다. */
    private RotationResult reuse(UUID accountId, String familyId, AuditKind kind) {
        try {
            revokeFamily(accountId, familyId, kind.name());
            return new RotationResult.Reused(familyId);
        } catch (RefreshFamilyStoreException failure) {
            return new RotationResult.Unavailable();
        }
    }

    /** 감사 항목의 사건 종류. REUSE는 제시된 토큰이 이미 소비된 경우, CONCURRENT_LOSER는 같은 토큰을 다른 요청이 먼저 소비한 경우다. */
    enum AuditKind { REUSE, CONCURRENT_LOSER }

    /** 회수 경로에서 쓰는 폐기. 계정 마커가 이미 거부하므로 폐기 실패는 응답을 바꾸지 않는다. */
    private void bestEffortRevoke(UUID accountId, String familyId, String reason) {
        try {
            revokeFamily(accountId, familyId, reason);
        } catch (RefreshFamilyStoreException ignored) {
            // 폐기가 실패해도 응답은 거부(401)다. 같은 family를 다음 판정에서 다시 거부한다.
        }
    }

    private DynamoTransactions.Outcome rotateTransact(List<TransactWriteItem> items, String presentedHash) {
        String requestToken = SecureTokenGenerator.uuidV4().toString();
        DynamoTransactions.Outcome outcome = transactions.execute(items, requestToken);
        for (int reread = 1; outcome instanceof DynamoTransactions.Conflict && reread <= MAX_CONFLICT_REREADS; reread++) {
            pause();
            Map<String, AttributeValue> token = readToken(presentedHash);
            if (token == null) {
                throw new RefreshFamilyStoreException("token row vanished during a transaction conflict");
            }
            if (token.containsKey(CONSUMED_AT)) {
                // 다른 요청이 먼저 소비했다. 소비 조건 실패(인덱스 0)와 같은 재사용 경로다.
                return new DynamoTransactions.ConditionFailed(0);
            }
            outcome = transactions.execute(items, requestToken);
        }
        return outcome;
    }

    private RotationResult toRotationResult(DynamoTransactions.Outcome outcome, UUID accountId, String familyId, long absolute,
                                            LoginEvidence login) {
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> new RotationResult.Rotated(accountId, familyId, absolute, login);
            case DynamoTransactions.Conflict ignored -> new RotationResult.Unavailable();
            case DynamoTransactions.ConditionFailed failed -> switch (failed.index()) {
                case 0 -> reuse(accountId, familyId, AuditKind.CONCURRENT_LOSER);
                case 1 -> new RotationResult.Unavailable();
                case 2 -> {
                    bestEffortRevoke(accountId, familyId, "FAMILY_STATE");
                    yield new RotationResult.Invalid();
                }
                case 3 -> {
                    bestEffortRevoke(accountId, familyId, "ACCOUNT_DENIED");
                    yield new RotationResult.AccountDenied();
                }
                case 4 -> new RotationResult.EntitlementDenied();
                default -> new RotationResult.Unavailable();
            };
        };
    }

    private Map<String, AttributeValue> readToken(String tokenHash) {
        return getItem(Map.of(PK, s(RT_PREFIX + tokenHash), SK, s(TOKEN_SK)));
    }

    private Map<String, AttributeValue> readFamily(UUID accountId, String familyId) {
        return getItem(Map.of(PK, s(ACCOUNT_PREFIX + accountId), SK, s(FAMILY_PREFIX + familyId)));
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(key)
                    .consistentRead(true)
                    .build()).item();
        } catch (SdkException failure) {
            throw new RefreshFamilyStoreException("refresh read failed", failure);
        }
        return item == null || item.isEmpty() ? null : item;
    }

    private Map<String, AttributeValue> tokenItem(
            RefreshMaterial material, UUID accountId, String familyId,
            long issuedAt, long familyCreatedAt, long absolute) {
        return Map.of(
                PK, s(RT_PREFIX + material.tokenHash()),
                SK, s(TOKEN_SK),
                FAMILY_ID, s(familyId),
                ACCOUNT_ID, s(accountId.toString()),
                ISSUED_AT, n(issuedAt),
                EXPIRES_AT, n(issuedAt + RefreshTokenLifetime.IDLE.getSeconds()),
                FAMILY_CREATED_AT, n(familyCreatedAt),
                SCHEMA_VERSION, n(RefreshTokenLifetime.SCHEMA_VERSION),
                // TTL은 정리용이다. 절대 만료 뒤 정리 여유를 더한다. 판정에는 쓰지 않는다.
                TTL, n(absolute + consumedRetentionSeconds));
    }

    /**
     * 계정 상태 조건: ACTIVE, devAiAccess=GRANTED, 두 회수 마커가 family 생성 시각보다 과거(또는 없음)다.
     * 마커와 family 시각 비교는 엄격 부등호라 같은 초의 차단은 거부한다.
     */
    private TransactWriteItem accountStatusCheck(UUID accountId, long familyCreatedAt) {
        return usableSince(accountStatusTable, accountId, familyCreatedAt);
    }

    /** ACTIVE와 GRANTED이고, 폐기 시각이 없거나 authenticatedAt보다 앞이다. 재동의도 같은 조건을 쓴다. */
    static TransactWriteItem usableSince(String accountStatusTable, UUID accountId, long authenticatedAt) {
        return DynamoTransactions.check(accountStatusTable,
                Map.of(ACCOUNT_ID, s(accountId.toString())),
                "#s = :active AND #d = :granted"
                        + " AND (attribute_not_exists(#rv) OR #rv < :fc)"
                        + " AND (attribute_not_exists(#mrv) OR #mrv < :fc)",
                Map.of("#s", "accountStatus", "#d", "devAiAccess",
                        "#rv", "revokedAfter", "#mrv", "mcpRevokedAfter"),
                Map.of(":active", s("ACTIVE"), ":granted", s("GRANTED"), ":fc", n(authenticatedAt)));
    }

    private TransactWriteItem credentialVersionCheck(UUID accountId, long version) {
        return DynamoTransactions.check(identityTable,
                Map.of(PK, s(ACCOUNT_PREFIX + accountId), SK, s(DynamoCredentialAdapter.CREDENTIAL_SK)),
                "attribute_exists(#pk) AND " + DynamoCredentialAdapter.versionCondition(version),
                Map.of("#pk", PK, "#cv", DynamoCredentialAdapter.VERSION),
                Map.of(":cv", n(version)));
    }

    /** 미완료 회수 표식이 없어야 한다(종결된 표식은 허용). */
    private TransactWriteItem pendingCheck(UUID accountId) {
        return DynamoTransactions.check(identityTable,
                Map.of(PK, s(PENDING_PREFIX + accountId), SK, s(PENDING_SK)),
                "attribute_not_exists(#pk) OR attribute_exists(#res)",
                Map.of("#pk", PK, "#res", "resolvedAt"),
                Map.of());
    }

    private void requireKnownSchema(Map<String, AttributeValue> item) {
        long version = num(item, SCHEMA_VERSION);
        if (version < 1 || version > RefreshTokenLifetime.SCHEMA_VERSION) {
            // 이 코드가 해석할 수 없는 행이다. 판정하지 않고 거부(503)한다.
            throw new RefreshFamilyStoreException("unsupported refresh row schemaVersion");
        }
    }

    private void pause() {
        if (retryDelayMillis == 0) {
            return;
        }
        try {
            Thread.sleep(retryDelayMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RefreshFamilyStoreException("interrupted while re-reading after a conflict", interrupted);
        }
    }

    /** 로그용 계정 참조. 원문 계정 ID를 남기지 않는다. Slf4jDevAiAuditAdapter.accountRef와 같은 식(그 메서드는 패키지 밖이라 재사용하지 못함). */
    static String accountRef(UUID accountId) {
        String canonical = accountId.toString().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, ACCOUNT_REF_HEX_LENGTH);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }

    private long nowSeconds() {
        return clock.instant().getEpochSecond();
    }

    private static String str(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw new RefreshFamilyStoreException("refresh row attribute is missing: " + name);
        }
        return value.s();
    }

    /** 이 속성이 없는 이전 family는 증거가 없는 로그인이다. */
    private static LoginEvidence loginOf(Map<String, AttributeValue> family) {
        return new LoginEvidence(textOrNull(family, LOGIN_METHOD), numberOrNull(family, AUTHENTICATED_AT),
                textOrNull(family, LOGIN_INTERACTION), textOrNull(family, LOGIN_REF), numberOrNull(family, LOGIN_COMPLETED_AT));
    }

    private static void putText(Map<String, AttributeValue> item, String name, String value) {
        if (value != null) {
            item.put(name, s(value));
        }
    }

    private static String textOrNull(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static Long numberOrNull(Map<String, AttributeValue> item, String name) {
        return item.containsKey(name) ? (Long) num(item, name) : null;
    }

    private static UUID uuid(Map<String, AttributeValue> item, String name) {
        try {
            return UUID.fromString(str(item, name));
        } catch (IllegalArgumentException malformed) {
            throw new RefreshFamilyStoreException("refresh row account id is malformed", malformed);
        }
    }

    private static long num(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.n() == null) {
            throw new RefreshFamilyStoreException("refresh row attribute is missing: " + name);
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException malformed) {
            throw new RefreshFamilyStoreException("refresh row attribute is not a number: " + name, malformed);
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static final String NOT_EXISTS_PK = "attribute_not_exists(#pk)";
    private static final Map<String, String> NAMES_PK = Map.of("#pk", PK);
}
