package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link AccountRegistrationPort}의 DynamoDB 구현(YOU-CORE 항목 2).
 *
 * <p>항목 순서는 고정이다. [0] EMAIL# 잠금, [1] LOGIN# 잠금, [2] PROFILE, [3] CRED#PASSWORD,
 * [4] account-status(INACTIVE, version 1), [5] 감사, [6] 약관 동의 기록(공통 계정에는 없다). 취소 인덱스 0은 이메일 중복, 1은 로그인 ID 중복이다.
 * 2~6은 무작위 키 충돌이므로 409가 아니라 장애(503)로 끝낸다.
 *
 * <p>인증 전 잠금은 {@code pendingExpiresAt}이 지난 뒤에만 인수할 수 있다. 인증된 잠금
 * ({@code verifiedAt} 존재)은 시간이 지나도 인수하지 않는다. 이메일 소유의 판정 원천은 EMAIL# 항목의
 * accountId 하나다. PROFILE의 primaryEmail은 판정에 쓰지 않는다.
 * 표식({@link #LEGACY_UNVERIFIED})이 있는 이메일 잠금은 가입으로 넘겨받을 수 없다. 결과는 이메일 중복과 같다.
 */
public class DynamoAccountRegistrationAdapter implements AccountRegistrationPort, CommonAccountRegistrationPort {

    static final int SCHEMA_VERSION = 1;
    /** 이전한 계정의 이메일 잠금 표식. 값과 무관하게 속성이 있으면 표식이 있는 것으로 본다(RPL-562). */
    static final String LEGACY_UNVERIFIED = "legacyUnverified";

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
        // [6] 연령 확인과 약관 동의(부록 O.6)
        return write(new NewCommonAccount(account.accountId(), account.email(), account.loginId(), account.passwordHash()),
                List.of(DynamoTermsConsent.put(identityTable, account.accountId(), account.consent())));
    }

    @Override
    public RegistrationResult registerCommon(NewCommonAccount account) {
        return write(Objects.requireNonNull(account), List.of());
    }

    /** 두 가입의 계정 쓰기와 중복 판정은 여기 한 곳이다. {@code consent}는 계정과 함께 성공하거나 함께 실패한다. */
    private RegistrationResult write(NewCommonAccount account, List<TransactWriteItem> consent) {
        UUID accountId = account.accountId();
        String emailKey = normalizeEmail(account.email());  // 쓰기 전에 거부한다(fail-closed)
        String accountKey = "ACCT#" + accountId;
        long now = clock.instant().getEpochSecond();
        String auditSk = DynamoAuditKeys.sk(now);

        List<TransactWriteItem> items = new ArrayList<>(List.of(
                // [0] 이메일 잠금: 없거나, 인증 전이고 pending이 만료됐고 표식이 없는 경우에만 인수한다.
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("EMAIL#" + emailKeyer.indexKey(emailKey)), "sk", s("OWNER"),
                                "accountId", s(accountId.toString()),
                                "pendingExpiresAt", n(now + pendingWindow.getSeconds()),
                                "schemaVersion", n(SCHEMA_VERSION)),
                        "attribute_not_exists(#pk) OR (attribute_not_exists(#va) AND attribute_not_exists(#lu) AND #pe < :now)",
                        Map.of("#pk", "pk", "#va", "verifiedAt", "#lu", LEGACY_UNVERIFIED, "#pe", "pendingExpiresAt"),
                        Map.of(":now", n(now))),
                // [1] 로그인 ID 잠금
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s("LOGIN#" + account.loginId()), "sk", s("OWNER"),
                                "accountId", s(accountId.toString())),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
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
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of())));
        items.addAll(consent);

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

    /** 공통 규칙({@link DevAiEmail#normalize}, RPL-562)을 쓴다. 쓸 수 없는 이메일이면 어떤 쓰기도 하기 전에 거부한다. */
    static String normalizeEmail(String email) {
        return DevAiEmail.normalize(email).orElseThrow(
                () -> new IllegalArgumentException("email is not a usable address"));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
