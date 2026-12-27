package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.Answer;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.RevocationSource;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.Verdict;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL Identity 행을 DynamoDB 항목 Map으로 바꾸는 순수 함수다(매핑 명세 §1·§4, 논리 모델 §3·§6·§7).
 *
 * <p>이메일 잠금 키는 런타임과 같은 규칙을 쓴다. 정규화는 {@link DevAiEmail#normalize}(trim + NFC + 소문자)로,
 * 키 생성은 호출자가 넘긴 {@link EmailIndexKeyer}(런타임 HMAC 구현)로 한다. 평문 키 구현은 거부한다.
 *
 * <p>계정 하나의 검증이 실패하면 그 계정의 항목은 만들지 않고 이슈만 남긴다(fail-closed, 조용한 기본값 금지).
 * 이메일·로그인 ID 중복은 여기서 막지 않고 {@link IdentityMigrationVerifier}가 항목 수준에서 찾는다.
 */
public final class IdentityItemConverter {

    /** 런타임 쓰기 값과 같은 스키마 버전({@code DynamoAccountRegistrationAdapter.SCHEMA_VERSION}). */
    static final long SCHEMA_VERSION = 1L;
    static final long MICROS_PER_SECOND = 1_000_000L;
    /**
     * 시각 속성의 마이크로초 보조 속성 접미사. 기존 속성(epoch 초, Number)은 런타임 판독기가 쓰므로 그대로 두고,
     * 손실되던 마이크로초는 {@code <속성>Micros}(epoch 마이크로초, Number)에 따로 쓴다(RPL-565, 설계 §7.2 원본 보존).
     */
    static final String MICROS_SUFFIX = "Micros";
    /** 구글 외 provider는 Dynamo 쪽 키 접두가 확정되지 않았으므로 거부한다(매핑 명세 UNK-H, 1.2절). */
    static final String SUPPORTED_PROVIDER = "google";
    /** WITHDRAWN은 Dynamo 대응이 확정되지 않았으므로 추정 매핑하지 않는다(매핑 명세 UNK-E). */
    static final Set<String> MAPPED_STATUSES = Set.of("ACTIVE", "INACTIVE", "SUSPENDED");
    static final Set<String> DEV_AI_ACCESS_VALUES = Set.of("GRANTED", "REVOKED");

    private final EmailIndexKeyer emailKeyer;
    private final RevocationSource revocations;

    /** 회수 판정은 모름으로 둔다. Finance 행이 있는 계정은 거부된다(계약 §3.19). */
    public IdentityItemConverter(EmailIndexKeyer emailKeyer) {
        this(emailKeyer, IdentityFinanceEntitlement.UNKNOWN_SOURCE);
    }

    public IdentityItemConverter(EmailIndexKeyer emailKeyer, RevocationSource revocations) {
        this.emailKeyer = IdentityMigrationGuards.requireRuntimeKeyer(emailKeyer);
        this.revocations = Objects.requireNonNull(revocations, "revocations");
    }

    public ConversionResult convert(Snapshot source) {
        Objects.requireNonNull(source, "source");
        List<MigratedItem> items = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        Set<UUID> accepted = new LinkedHashSet<>();
        Set<UUID> rejected = new HashSet<>();

        Set<UUID> accountIds = new HashSet<>();
        for (AccountRow account : source.accounts()) {
            accountIds.add(account.id());
        }

        Map<UUID, CredentialRow> credentials = new HashMap<>();
        for (CredentialRow credential : source.credentials()) {
            if (credentials.putIfAbsent(credential.accountId(), credential) != null) {
                issues.add(Issue.of(Code.DUPLICATE_KEY, "password_credentials.account_id", id(credential.accountId())));
            }
            if (!accountIds.contains(credential.accountId())) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "password_credentials.account_id", id(credential.accountId())));
            }
        }

        Map<UUID, List<ExternalRow>> financeRows = new HashMap<>();
        for (ExternalRow external : source.externals()) {
            if (IdentityFinanceEntitlement.isFinance(external)) {
                financeRows.computeIfAbsent(external.accountId(), k -> new ArrayList<>()).add(external);
            }
        }

        // 회수 목록은 이 변환 호출에서 한 번만 읽는다. 계정 답은 모두 이 한 목록에서 나온다.
        RevocationList list = financeRows.isEmpty() ? null : revocations.read();
        for (AccountRow account : source.accounts()) {
            List<ExternalRow> finance = financeRows.getOrDefault(account.id(), List.of());
            Answer answer = finance.isEmpty() ? null : list.answerFor(account.id());
            List<Issue> own = validateAccount(account, credentials.get(account.id()));
            own.addAll(validateFinance(account.id(), finance, answer));
            if (!own.isEmpty()) {
                issues.addAll(own);
                rejected.add(account.id());
                continue;
            }
            String email = DevAiEmail.normalize(account.primaryEmail()).orElseThrow();
            items.addAll(accountItems(account, credentials.get(account.id()), email));
            if (!finance.isEmpty()) {
                items.add(financeItem(account.id(), finance.get(0), answer));
            }
            accepted.add(account.id());
        }

        for (ExternalRow external : source.externals()) {
            UUID owner = external.accountId();
            if (!accountIds.contains(owner)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "external_identities.account_id", id(owner)));
                continue;
            }
            if (IdentityFinanceEntitlement.isFinance(external)) {
                // 자격 행은 계정 단계에서 판정하고 항목을 만든다. 외부 로그인 항목은 만들지 않는다.
                continue;
            }
            if (rejected.contains(owner)) {
                issues.add(Issue.of(Code.REJECTED_PARENT, "external_identities", id(owner)));
                continue;
            }
            List<Issue> own = validateExternal(external);
            if (!own.isEmpty()) {
                issues.addAll(own);
                continue;
            }
            items.addAll(externalItems(external));
        }
        return new ConversionResult(items, issues, accepted);
    }

    /** 검증기와 같이 쓰는 판정: provider와 subject가 변환 가능한 외부 계정만 항목을 만든다. */
    static boolean isUsableExternal(ExternalRow external) {
        return SUPPORTED_PROVIDER.equals(external.provider())
                && external.providerSubject() != null
                && !external.providerSubject().isBlank();
    }

    static long floorSeconds(long micros) {
        return Math.floorDiv(micros, MICROS_PER_SECOND);
    }

    /** 이메일 잠금 키 값. 검증기도 같은 함수를 쓴다. */
    static String emailLockPk(EmailIndexKeyer keyer, String normalizedEmail) {
        return "EMAIL#" + keyer.indexKey(normalizedEmail);
    }

    private List<Issue> validateAccount(AccountRow account, CredentialRow credential) {
        String id = id(account.id());
        List<Issue> out = new ArrayList<>();
        if (account.primaryEmail() == null || account.primaryEmail().isBlank()) {
            out.add(Issue.of(Code.MISSING_VALUE, "primary_email", id));
        } else if (DevAiEmail.normalize(account.primaryEmail()).isEmpty()) {
            out.add(Issue.of(Code.INVALID_EMAIL, "primary_email", id));
        }
        if (account.status() == null) {
            out.add(Issue.of(Code.MISSING_VALUE, "status", id));
        } else if (!MAPPED_STATUSES.contains(account.status())) {
            out.add(Issue.of(Code.UNKNOWN_ENUM, "status", id));
        }
        if (account.version() < 0) {
            out.add(Issue.of(Code.INVALID_VALUE, "version", id));
        }
        if (account.devAiAccess() != null && !DEV_AI_ACCESS_VALUES.contains(account.devAiAccess())) {
            out.add(Issue.of(Code.UNKNOWN_ENUM, "dev_ai_access", id));
        }
        if (credential == null) {
            out.add(Issue.of(Code.MISSING_VALUE, "password_credentials", id));
        } else {
            if (credential.loginId() == null || credential.loginId().isBlank()) {
                out.add(Issue.of(Code.MISSING_VALUE, "login_id", id));
            }
            if (credential.passwordHash() == null || credential.passwordHash().isBlank()) {
                out.add(Issue.of(Code.MISSING_VALUE, "password_hash", id));
            }
            if (credential.credentialRevision() < 0) {
                out.add(Issue.of(Code.INVALID_VALUE, "credential_revision", id));
            }
        }
        return out;
    }

    private List<Issue> validateExternal(ExternalRow external) {
        String id = id(external.accountId());
        List<Issue> out = new ArrayList<>();
        if (!SUPPORTED_PROVIDER.equals(external.provider())) {
            out.add(Issue.of(Code.UNKNOWN_ENUM, "provider", id));
        }
        if (external.providerSubject() == null || external.providerSubject().isBlank()) {
            out.add(Issue.of(Code.MISSING_VALUE, "provider_subject", id));
        }
        return out;
    }

    /**
     * Finance 자격 행 하나를 판정한다. 행이 둘 이상이거나, 주소가 계정 UUID와 다르거나, 판정이 모름이면 계정을 거부한다.
     * 계정 전체를 거부하는 이유: 자격만 빼고 옮기면 계정이 자격 없이 완성된 것처럼 보인다.
     */
    private static List<Issue> validateFinance(UUID accountId, List<ExternalRow> rows, Answer answer) {
        List<Issue> out = new ArrayList<>();
        if (rows.isEmpty()) {
            return out;
        }
        String id = id(accountId);
        if (rows.size() > 1) {
            out.add(Issue.of(Code.FINANCE_DUPLICATE, "external_identities.provider", id));
            return out;
        }
        if (!id.equals(rows.get(0).providerSubject())) {
            out.add(Issue.of(Code.FINANCE_SUBJECT_MISMATCH, "provider_subject", id));
        }
        if (answer.verdict() == Verdict.UNKNOWN) {
            out.add(Issue.of(Code.FINANCE_REVOCATION_UNKNOWN, IdentityFinanceEntitlement.SK, id));
        }
        return out;
    }

    /**
     * 자격 항목 하나. 계정 키 아래 정렬 키 {@code ENT#FINANCE_HARNESS}에 쓴다(회원 서비스 읽기 코드와 같다).
     * {@code REVOKED}일 때만 회수 시각을 쓴다. {@code GRANTED}에는 회수 시각 속성을 두지 않는다(명세 §1.2b).
     */
    private static MigratedItem financeItem(UUID accountId, ExternalRow row, Answer answer) {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put(IdentityFinanceEntitlement.STATE, IdentityFinanceEntitlement.stateOf(answer.verdict()));
        attributes.put(IdentityFinanceEntitlement.GRANTED_AT, floorSeconds(row.createdAtMicros()));
        attributes.put(IdentityFinanceEntitlement.GRANTED_AT_MICROS, row.createdAtMicros());
        attributes.put(IdentityFinanceEntitlement.SOURCE_ATTRIBUTE, IdentityFinanceEntitlement.SOURCE);
        if (answer.verdict() == Verdict.REVOKED) {
            attributes.put(IdentityFinanceEntitlement.REVOKED_AT, answer.revokedAtEpochSeconds());
        }
        return new MigratedItem(Table.IDENTITY, "ACCT#" + id(accountId), IdentityFinanceEntitlement.SK, attributes);
    }

    private List<MigratedItem> accountItems(AccountRow account, CredentialRow credential, String email) {
        String id = id(account.id());
        String accountPk = "ACCT#" + id;
        List<MigratedItem> out = new ArrayList<>();
        out.add(new MigratedItem(Table.IDENTITY, accountPk, "PROFILE", Map.of(
                "primaryEmail", email,
                "createdAt", floorSeconds(account.createdAtMicros()),
                "createdAtMicros", account.createdAtMicros(),
                "schemaVersion", SCHEMA_VERSION)));
        // §1.3a: PG에는 인증 여부 열이 없다. 근거 없는 이전 잠금은 표식만 쓰고 verifiedAt·pendingExpiresAt은 쓰지 않는다.
        out.add(new MigratedItem(Table.IDENTITY, emailLockPk(emailKeyer, email), "OWNER", Map.of(
                "accountId", id,
                "legacyUnverified", Boolean.TRUE,
                "schemaVersion", SCHEMA_VERSION)));
        out.add(new MigratedItem(Table.IDENTITY, "LOGIN#" + credential.loginId(), "OWNER", Map.of(
                "accountId", id)));
        out.add(new MigratedItem(Table.IDENTITY, accountPk, "CRED#PASSWORD", Map.of(
                "loginId", credential.loginId(),
                "passwordHash", credential.passwordHash(),
                "credentialRevision", credential.credentialRevision())));
        Map<String, Object> status = new HashMap<>();
        status.put("accountId", id);
        status.put("accountStatus", account.status());
        status.put("version", account.version());
        status.put("updatedAt", floorSeconds(account.updatedAtMicros()));
        status.put("updatedAtMicros", account.updatedAtMicros());
        if (account.devAiAccess() != null) {
            status.put("devAiAccess", account.devAiAccess());
        }
        out.add(new MigratedItem(Table.ACCOUNT_STATUS, id, null, status));
        return out;
    }

    private List<MigratedItem> externalItems(ExternalRow external) {
        String id = id(external.accountId());
        String ownerPk = "EXT#" + external.provider() + "#" + external.providerSubject();
        return List.of(
                new MigratedItem(Table.IDENTITY, ownerPk, "OWNER", Map.of(
                        "accountId", id,
                        "createdAt", floorSeconds(external.createdAtMicros()),
                        "createdAtMicros", external.createdAtMicros())),
                // 역참조는 런타임 형태(linkedAt만)를 따른다. DynamoGoogleAccountAdapter [3]과 같다.
                // 계정은 키(ACCT#<id>)로 식별한다. Aurora에는 linkedAt이 없어 created_at을 쓴다(추천, 매핑 명세 §1.2의 Owner 결정 전).
                // linkedAtMicros는 검증기가 원천과 대조하기 위해서만 쓴다. 역변환은 linkedAt을 읽지 않고 외부 계정 createdAt만 읽는다.
                new MigratedItem(Table.IDENTITY, "ACCT#" + id, ownerPk, Map.of(
                        "linkedAt", floorSeconds(external.createdAtMicros()),
                        "linkedAtMicros", external.createdAtMicros())));
    }

    private static String id(UUID accountId) {
        return accountId.toString();
    }
}
