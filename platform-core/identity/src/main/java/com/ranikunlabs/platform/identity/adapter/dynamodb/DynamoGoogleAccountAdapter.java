package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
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
 * <p>신규 가입 Transact 항목 순서(고정): [0] 가입 대기 소비 [1] EMAIL# 잠금(HMAC 키, 인증 완료 시각 기록) [2] EXT#google#sub 잠금
 * [3] PROFILE [4] ACCT 역참조 EXT#google#sub(linkedAt) [5] account-status ACTIVE version 1 [6] 감사 [7] 약관 동의 기록.
 * LOGIN#·CRED#PASSWORD·GRANT_PENDING#은 쓰지 않는다.
 *
 * <p>Open Beta(RPL-446, 2026-12-22 Owner 결정): 검증된 신규 계정은 [5]에서 {@code devAiAccess=GRANTED}로 만든다.
 * 조건은 [5]의 "행 없음"과 마지막 항목의 회수 미완료 표식 없음이다. 그래서 기존 값(REVOKED 등)을 덮어쓰지 않는다. 연결된 계정 로그인은 쓰기가 없다.
 *
 * <p>[1]의 조건은 "잠금이 없거나, 인증 완료가 아니고 표식이 없음"이다. 표식이 있는 이메일 잠금은 가입으로 넘겨받을 수 없다(RPL-562).
 * 인증 전 잠금(비밀번호 가입의 pending)은 Google 검증 소유자가 인수한다.
 * 인수된 잠금의 기존 가입은 이메일 확인 Transact의 {@code accountId = :acct} 조건 때문에 나중에 실패한다(선점 무력화).
 * 인수는 그 가입이 INACTIVE이고, 이용 자격이 회수되지 않았고, 회수 미완료 표식이 없을 때만 한다. 같은 Transact의 조건이라
 * 운영자의 정지·회수와 동시에 실행돼도 둘 중 하나만 성립한다. 조건이 어긋나면 {@link GoogleAccountPort.TakeoverRefused}다.
 * [2]가 실패하면 같은 sub의 동시 가입이므로 다시 읽는다. 그 밖의 실패는 장애로 끝낸다.
 */
public class DynamoGoogleAccountAdapter implements GoogleAccountPort {

    static final int SCHEMA_VERSION = 1;
    /** 외부 계정 잠금 키(계약 §4.2). 이메일 평문은 키·속성 어디에도 쓰지 않는다. */
    static final String EXT_PREFIX = "EXT#google#";
    private static final int MAX_ATTEMPTS = 3;
    private static final String LEGACY_UNVERIFIED = DynamoAccountRegistrationAdapter.LEGACY_UNVERIFIED;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final EmailIndexKeyer emailKeyer;
    private final DynamoTransactions transactions;
    private final boolean signupEnabled;

    public DynamoGoogleAccountAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                      Clock clock, EmailIndexKeyer emailKeyer, long conflictRetryDelayMillis) {
        this(dynamo, identityTable, accountStatusTable, clock, emailKeyer, conflictRetryDelayMillis, true);
    }

    /**
     * @param signupEnabled false면 새 계정을 만드는 분기(EXT·EMAIL 잠금 생성·인수)를 쓰기 전에 {@link GoogleAccountPort.SignupClosed}로 끝낸다.
     *                      연결된 외부 계정 로그인({@link GoogleAccountPort.Linked})과 이메일 중복 판정은 스위치와 무관하게 그대로다.
     */
    public DynamoGoogleAccountAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                      Clock clock, EmailIndexKeyer emailKeyer, long conflictRetryDelayMillis,
                                      boolean signupEnabled) {
        this.signupEnabled = signupEnabled;
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    /** 읽기만 한다. 신규 가입은 확인 요청({@link #confirmSignup})에서만 쓴다. */
    @Override
    public Resolution resolve(String sub, String normalizedEmail, boolean emailAuthoritative) {
        Map<String, AttributeValue> linked = externalLink(sub);
        if (!linked.isEmpty()) {
            // 이미 연결된 외부 계정은 이메일 권위 조건 없이 로그인한다.
            return new Linked(UUID.fromString(linked.get("accountId").s()));
        }
        if (!emailAuthoritative) {
            // 권위 없는 이메일로는 가입·잠금 인수·email_in_use 판정을 하지 않는다.
            return new NotAuthoritative();
        }
        Map<String, AttributeValue> emailOwner = emailOwner(normalizedEmail);
        if (ownedByOther(emailOwner)) {
            // 같은 이메일의 인증 완료 계정 또는 표식이 있는 잠금이 있다. 자동 연결하지 않는다. 두 번의 읽기 사이에 이 외부 계정의 가입이 끝났으면 본인 계정이다.
            linked = externalLink(sub);
            if (!linked.isEmpty()) {
                return new Linked(UUID.fromString(linked.get("accountId").s()));
            }
            return new EmailInUse(UUID.fromString(emailOwner.get("accountId").s()));
        }
        return signupEnabled ? new SignupEligible() : new SignupClosed();
    }

    @Override
    public Confirmation confirmSignup(String pendingHash, String sub, String normalizedEmail, UUID candidateAccountId, long now,
                                      TermsConsent consent) {
        if (!signupEnabled) {
            // 확인 화면이 떠 있는 동안 가입이 닫혔다. 아무것도 쓰지 않는다(인수 포함).
            return new SignupClosed();
        }
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (!externalLink(sub).isEmpty()) {
                return new PendingGone();
            }
            Map<String, AttributeValue> emailOwner = emailOwner(normalizedEmail);
            if (ownedByOther(emailOwner)) {
                // 두 번의 읽기 사이에 다른 탭이 이 가입을 끝냈으면 이메일 중복이 아니라 이미 끝난 대기다.
                if (!externalLink(sub).isEmpty()) {
                    return new PendingGone();
                }
                return new EmailInUse(UUID.fromString(emailOwner.get("accountId").s()));
            }
            // 인증 전(pending) 잠금의 소유자. 없으면 null이다. 인증 완료 잠금과 표식이 있는 잠금은 위에서 끝났다.
            String pendingOwner = emailOwner.isEmpty() ? null : emailOwner.get("accountId").s();
            Confirmation created;
            try {
                created = tryCreate(pendingHash, sub, normalizedEmail, candidateAccountId, now, pendingOwner, consent);
            } catch (AccountStatusStoreException unknown) {
                // 결과를 모른다. 이 요청이 만든 계정이 있으면 성공이고, 아니면 장애로 끝낸다.
                Map<String, AttributeValue> linked = externalLink(sub);
                if (!linked.isEmpty() && candidateAccountId.toString().equals(linked.get("accountId").s())) {
                    return new Created(candidateAccountId);
                }
                throw unknown;
            }
            if (created != null) {
                return created;
            }
            // 잠금 또는 외부 계정 경쟁에서 졌다. 다시 읽으면 상대 상태(인증 완료 포함)가 보인다.
        }
        throw new AccountStatusStoreException("google signup kept conflicting", new IllegalStateException("conflict"));
    }

    private Map<String, AttributeValue> externalLink(String sub) {
        return get(identityTable, Map.of("pk", s(EXT_PREFIX + sub), "sk", s("OWNER")));
    }

    private Map<String, AttributeValue> emailOwner(String normalizedEmail) {
        return get(identityTable, Map.of("pk", s("EMAIL#" + emailKeyer.indexKey(normalizedEmail)), "sk", s("OWNER")));
    }

    /**
     * null이면 경쟁에서 졌다는 뜻이다(호출자가 다시 읽는다). pendingOwner가 있으면 그 pending 잠금을 인수하고,
     * 인수당한 계정 쪽에 DEV_AI_GOOGLE_PENDING_TAKEOVER 감사를 같은 Transact로 남긴다.
     * EMAIL# 조건은 읽은 소유자와 같을 때만 통과하므로 읽은 뒤 잠금이 바뀌었으면 실패 후 다시 읽는다.
     */
    private Confirmation tryCreate(String pendingHash, String sub, String email, UUID accountId, long now, String pendingOwner,
                                   TermsConsent consent) {
        String emailPk = "EMAIL#" + emailKeyer.indexKey(email);
        String acct = accountId.toString();
        String auditSk = DynamoAuditKeys.sk(now);
        List<TransactWriteItem> items = new java.util.ArrayList<>(List.of(
                // [0] 가입 대기 소비. 두 번 누르거나 만료된 확인은 여기서 끝난다.
                DynamoGoogleSignupPendingAdapter.consume(identityTable, pendingHash, GoogleSignupPendingPort.Kind.SIGNUP, now),
                // [1] 잠금이 없을 때는 아무도 새로 만들지 않았어야 하고, pending일 때는 읽은 소유자 그대로이고 표식이 없어야 한다.
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(emailPk), "sk", s("OWNER"),
                                "accountId", s(acct), "verifiedAt", n(now),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        pendingOwner == null
                                ? "attribute_not_exists(#pk)"
                                : "attribute_exists(#pk) AND attribute_not_exists(#va)"
                                        + " AND attribute_not_exists(#lu) AND #acct = :prev",
                        pendingOwner == null
                                ? Map.of("#pk", "pk")
                                : Map.of("#pk", "pk", "#va", "verifiedAt", "#lu", LEGACY_UNVERIFIED, "#acct", "accountId"),
                        pendingOwner == null ? Map.of() : Map.of(":prev", s(pendingOwner))),
                // [2] 외부 계정 잠금(sub당 한 계정)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(EXT_PREFIX + sub), "sk", s("OWNER"),
                                "accountId", s(acct), "createdAt", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [3] 프로필
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s("PROFILE"),
                                "primaryEmail", s(email), "createdAt", n(now),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [4] 역참조: 계정 -> 외부 계정(비밀번호 없음)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s(EXT_PREFIX + sub),
                                "linkedAt", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [5] ACTIVE와 Open Beta 자격을 한 번에 만든다. 행이 이미 있으면 전체가 실패한다.
                DynamoTransactions.put(accountStatusTable, Map.of(
                                "accountId", s(acct), "accountStatus", s("ACTIVE"),
                                DynamoAccountStatusStoreAdapter.DEV_AI_ACCESS, s("GRANTED"),
                                "version", n(1), "updatedAt", n(now)),
                        "attribute_not_exists(#k)", Map.of("#k", "accountId"), Map.of()),
                // [6] 가입 감사(계약 L.8)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("ACCT#" + acct), "sk", s(auditSk),
                                "action", s("DEV_AI_GOOGLE_SIGNUP"), "at", n(now),
                                "reason", s(DynamoEmailVerificationAdapter.AUTO_GRANT_REASON)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [7] 연령 확인과 약관 동의(부록 O.6)
                DynamoTermsConsent.put(identityTable, accountId, consent)));
        if (pendingOwner != null) {
            // [8] 인수당한 pending 계정 쪽 감사(계약 L.8). 같은 Transact라서 인수와 감사가 함께 성공하거나 함께 실패한다.
            items.add(DynamoTransactions.put(identityTable, Map.of(
                            "pk", s("ACCT#" + pendingOwner), "sk", s(DynamoAuditKeys.sk(now)),
                            "action", s("DEV_AI_GOOGLE_PENDING_TAKEOVER"), "at", n(now),
                            "takenOverBy", s(acct)),
                    "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
            // [9][10] 인수당할 가입이 아직 인증 전 그대로이고 운영자가 정지·회수하지 않았어야 한다.
            items.add(DynamoTransactions.check(accountStatusTable, Map.of("accountId", s(pendingOwner)),
                    "#s = :inactive AND (attribute_not_exists(#d) OR #d <> :revoked)",
                    Map.of("#s", "accountStatus", "#d", DynamoAccountStatusStoreAdapter.DEV_AI_ACCESS),
                    Map.of(":inactive", s("INACTIVE"), ":revoked", s("REVOKED"))));
            items.add(DynamoAccountStatusStoreAdapter.pendingCheck(identityTable, UUID.fromString(pendingOwner)));
        }
        // [마지막] 회수 미완료 표식이 열려 있으면 계정과 자격을 만들지 않는다(전체 실패).
        items.add(DynamoAccountStatusStoreAdapter.pendingCheck(identityTable, accountId));
        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(items,
                SecureTokenGenerator.uuidV4().toString());
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> new Created(accountId);
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> new PendingGone();
            // [1] 실패는 누가 잠금을 바꿨다는 뜻이다. 다시 읽으면 인증 완료이거나 표식이 있으면 EmailInUse, 아니면 새 pending을 본다.
            case DynamoTransactions.ConditionFailed failed when failed.index() == 1 || failed.index() == 2 -> null;
            case DynamoTransactions.ConditionFailed failed when pendingOwner != null
                    && (failed.index() == 9 || failed.index() == 10) -> new TakeoverRefused();
            case DynamoTransactions.ConditionFailed failed ->
                    throw new AccountStatusStoreException("google registration collided", new IllegalStateException("index " + failed.index()));
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException("google registration kept conflicting", new IllegalStateException("conflict"));
        };
    }

    @Override
    public void recordRefusal(UUID accountId, String action, String entry, long now) {
        try {
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable)
                    .item(auditItem(accountId, action, entry, "REFUSED", null, now))
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(Map.of("#pk", "pk")).build());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("google audit write failed", failure);
        }
    }

    /** 부록 M.4의 감사 항목. reason은 고정 사유 코드이고 없을 수 있다. 계정은 pk에만 있고 이메일·sub·토큰·연결 요청 값은 넣지 않는다. */
    static Map<String, AttributeValue> auditItem(UUID accountId, String action, String entry, String result,
                                                 String reason, long now) {
        Map<String, AttributeValue> item = new java.util.HashMap<>(Map.of("pk", s("ACCT#" + accountId), "sk", s(DynamoAuditKeys.sk(now)),
                "action", s(action), "at", n(now), "result", s(result), "entry", s(entry)));
        if (reason != null) {
            item.put("reason", s(reason));
        }
        return item;
    }

    /** 가입으로 넘겨받을 수 없는 이메일 잠금: 인증을 마쳤거나 표식이 있다(RPL-562). */
    private static boolean ownedByOther(Map<String, AttributeValue> emailOwner) {
        return emailOwner.containsKey("verifiedAt") || emailOwner.containsKey(LEGACY_UNVERIFIED);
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
