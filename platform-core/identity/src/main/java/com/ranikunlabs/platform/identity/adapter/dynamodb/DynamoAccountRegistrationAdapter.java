package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.UUID;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * {@link AccountRegistrationPort}의 DynamoDB 구현(YOU-CORE 항목 2).
 *
 * <p>항목 순서는 고정이다. [0] EMAIL# 잠금, [1] LOGIN# 잠금, [2] PROFILE, [3] CRED#PASSWORD,
 * [4] account-status(INACTIVE, version 1), [5] 감사, [6] 약관 동의 기록, [7] 가입 표식(서버가 로그인 ID를 만든 가입만).
 * 취소 인덱스 0은 이메일 중복, 1은 로그인 ID 중복이다. 2~7은 무작위 키 충돌이므로 409가 아니라 장애(503)로 끝낸다.
 *
 * <p>인증 전 잠금은 {@code pendingExpiresAt}이 지난 뒤에만 인수할 수 있다. 인증된 잠금
 * ({@code verifiedAt} 존재)은 시간이 지나도 인수하지 않는다. 이메일 소유의 판정 원천은 EMAIL# 항목의
 * accountId 하나다. PROFILE의 primaryEmail은 판정에 쓰지 않는다.
 */
public class DynamoAccountRegistrationAdapter implements AccountRegistrationPort {

    static final int SCHEMA_VERSION = 1;
    /** 가입 표식 행의 sk(pk는 ACCT#). 해시와 만료 시각만 두고 원문은 저장하지 않는다(RPL-673). */
    static final String SIGNUP_MARKER_SK = "SIGNUPMARKER";
    static final String MARKER_HASH = "markerHash";
    static final String MARKER_EXPIRES_AT = "expiresAt";
    /** LOGIN# 행의 표시. 서버가 만든 로그인 ID에만 있고, 표식이 지워진 뒤에도 남는다. */
    static final String SERVER_ISSUED = "serverIssued";

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final Clock clock;
    private final Duration pendingWindow;
    private final DynamoTransactions transactions;
    private final EmailIndexKeyer emailKeyer;

    /** 평문 이메일을 EMAIL# 키에 쓰는 기존 동작이다. Dev AI 경로는 HMAC 키 생성기를 받는 생성자를 쓴다. */
    public DynamoAccountRegistrationAdapter(
            DynamoDbClient dynamo,
            String identityTable,
            String accountStatusTable,
            Clock clock,
            Duration pendingWindow,
            long conflictRetryDelayMillis
    ) {
        this(dynamo, identityTable, accountStatusTable, clock, pendingWindow, conflictRetryDelayMillis,
                EmailIndexKeyer.PLAINTEXT_LEGACY);
    }

    /** @param emailKeyer EMAIL# 잠금 키 조각 생성기(DEC-167: HMAC-SHA256). */
    public DynamoAccountRegistrationAdapter(
            DynamoDbClient dynamo,
            String identityTable,
            String accountStatusTable,
            Clock clock,
            Duration pendingWindow,
            long conflictRetryDelayMillis,
            EmailIndexKeyer emailKeyer
    ) {
        this.emailKeyer = Objects.requireNonNull(emailKeyer);
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.clock = Objects.requireNonNull(clock);
        this.pendingWindow = Objects.requireNonNull(pendingWindow);
        if (pendingWindow.getSeconds() < 1) {
            throw new IllegalArgumentException("pendingWindow must be at least one second");
        }
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    @Override
    public RegistrationResult register(NewPasswordAccount account) {
        Objects.requireNonNull(account);
        UUID accountId = account.accountId();
        String emailKey = normalizeEmail(account.email());
        String accountKey = "ACCT#" + accountId;
        long now = clock.instant().getEpochSecond();
        String auditSk = "AUDIT#" + clock.instant() + "#" + SecureTokenGenerator.uuidV4();

        boolean serverIssued = account.signupMarkerHash() != null;
        Map<String, AttributeValue> login = new HashMap<>(Map.of(
                "pk", s("LOGIN#" + account.loginId()), "sk", s("OWNER"), "accountId", s(accountId.toString())));
        if (serverIssued) {
            login.put(SERVER_ISSUED, AttributeValue.builder().bool(true).build());
        }

        List<TransactWriteItem> items = new ArrayList<>(List.of(
                // [0] 이메일 잠금: 없거나, 인증 전이고 pending이 만료된 경우에만 인수한다.
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("EMAIL#" + emailKeyer.indexKey(emailKey)), "sk", s("OWNER"),
                                "accountId", s(accountId.toString()),
                                "pendingExpiresAt", n(now + pendingWindow.getSeconds()),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk) OR (attribute_not_exists(#va) AND #pe < :now)",
                        Map.of("#pk", "pk", "#va", "verifiedAt", "#pe", "pendingExpiresAt"),
                        Map.of(":now", n(now))),
                // [1] 로그인 ID 잠금
                DynamoTransactions.put(identityTable, login, "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [2] 프로필
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(accountKey), "sk", s("PROFILE"),
                                "primaryEmail", s(emailKey),
                                "createdAt", n(now),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [3] 비밀번호 자격증명(해시만 저장)
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(accountKey), "sk", s("CRED#PASSWORD"),
                                "loginId", s(account.loginId()),
                                "passwordHash", s(account.passwordHash()),
                                "credentialRevision", n(1)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [4] account-status: 가입 직후는 INACTIVE이고 devAiAccess는 쓰지 않는다.
                DynamoTransactions.put(accountStatusTable, Map.of(
                                "accountId", s(accountId.toString()),
                                "accountStatus", s("INACTIVE"),
                                "version", n(1),
                                "updatedAt", n(now)),
                        "attribute_not_exists(#k)", Map.of("#k", "accountId"), Map.of()),
                // [5] 가입 감사
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(accountKey), "sk", s(auditSk),
                                "action", s("REGISTER"),
                                "at", n(now)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                // [6] 연령 확인과 약관 동의(부록 O.6)
                DynamoTermsConsent.put(identityTable, accountId, account.consent())));
        if (serverIssued) {
            // [7] 가입 표식. 만료는 이메일 잠금의 인증 대기 기한과 같다.
            items.add(DynamoTransactions.put(identityTable, Map.of(
                            "pk", s(accountKey), "sk", s(SIGNUP_MARKER_SK),
                            MARKER_HASH, s(account.signupMarkerHash()),
                            MARKER_EXPIRES_AT, n(now + pendingWindow.getSeconds())),
                    "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        }

        // 같은 요청을 재시도할 때 같은 토큰을 쓴다. DynamoDB가 중복 생성을 막는다.
        String token = SecureTokenGenerator.uuidV4().toString();
        DynamoTransactions.Outcome outcome = transactions.executeWithRetry(items, token);
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> new Registered(accountId);
            case DynamoTransactions.ConditionFailed failed when failed.index() == 0 -> new DuplicateEmail();
            case DynamoTransactions.ConditionFailed failed when failed.index() == 1 -> new DuplicateLoginId();
            case DynamoTransactions.ConditionFailed failed -> {
                // 무작위 키 충돌이다. 409로 숨기지 않고 장애로 끝낸다(fail-closed).
                throw new AccountStatusStoreException("registration random key collided", new IllegalStateException("index " + failed.index()));
            }
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException("registration transaction kept conflicting", new IllegalStateException("conflict"));
        };
    }

    /** trim, NFC, 소문자(Locale.ROOT). Gmail 점 제거 같은 공급자별 규칙은 적용하지 않는다. */
    static String normalizeEmail(String email) {
        return Normalizer.normalize(email.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
