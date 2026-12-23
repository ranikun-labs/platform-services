package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.RevocationList;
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
    /** 외부 로그인 연결로 옮기는 provider. finance-reference는 연결이 아니라 이용 자격이라 {@link FinanceEntitlement}가 다룬다. 그 밖의 provider는 Dynamo 쪽 키 접두가 확정되지 않았으므로 거부한다(매핑 명세 UNK-H, 1.2절). */
    static final String SUPPORTED_PROVIDER = "google";
    /** WITHDRAWN은 Dynamo 대응이 확정되지 않았으므로 추정 매핑하지 않는다(매핑 명세 UNK-E). */
    static final Set<String> MAPPED_STATUSES = Set.of("ACTIVE", "INACTIVE", "SUSPENDED");
    static final Set<String> DEV_AI_ACCESS_VALUES = Set.of("GRANTED", "REVOKED");

    private final EmailIndexKeyer emailKeyer;

    public IdentityItemConverter(EmailIndexKeyer emailKeyer) {
        this.emailKeyer = IdentityMigrationGuards.requireRuntimeKeyer(emailKeyer);
    }

    /** 회수 목록을 확인하지 않은 변환. Finance 자격 행이 있으면 옮기지 않고 보고한다. */
    public ConversionResult convert(Snapshot source) {
        return convert(source, new RevocationList.NotConfirmed());
    }

    /** @param financeRevocations Finance 자격보다 먼저 적용하는 회수 목록 */
    public ConversionResult convert(Snapshot source, RevocationList financeRevocations) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(financeRevocations, "financeRevocations");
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

        for (AccountRow account : source.accounts()) {
            List<Issue> own = validateAccount(account, credentials.get(account.id()));
            if (!own.isEmpty()) {
                issues.addAll(own);
                rejected.add(account.id());
                continue;
            }
            String email = DevAiEmail.normalize(account.primaryEmail()).orElseThrow();
            items.addAll(accountItems(account, credentials.get(account.id()), email));
            accepted.add(account.id());
        }

        for (ExternalRow external : source.externals()) {
            UUID owner = external.accountId();
            if (!accountIds.contains(owner)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "external_identities.account_id", id(owner)));
                continue;
            }
            if (rejected.contains(owner)) {
                issues.add(Issue.of(Code.REJECTED_PARENT, "external_identities", id(owner)));
                continue;
            }
            if (FinanceEntitlement.isFinance(external)) {
                if (!FinanceEntitlement.subjectMatches(external)) {
                    issues.add(Issue.of(Code.ATTRIBUTE_MISMATCH, "provider_subject", id(owner)));
                } else if (financeRevocations instanceof RevocationList.Confirmed list) {
                    items.add(FinanceEntitlement.item(external, list));
                } else {
                    issues.add(Issue.of(Code.REVOCATION_NOT_PRESERVED, FinanceEntitlement.SK, id(owner)));
                }
                continue;
            }
            List<Issue> own = validateExternal(external);
            if (!own.isEmpty()) {
                issues.addAll(own);
                continue;
            }
            items.addAll(externalItems(external));
        }
        int revokedWithoutFinanceRow = 0;
        if (financeRevocations instanceof RevocationList.Confirmed list) {
            Set<UUID> withFinanceRow = new HashSet<>();
            source.externals().stream().filter(FinanceEntitlement::isFinance).forEach(row -> withFinanceRow.add(row.accountId()));
            for (FinanceEntitlement.Revocation revocation : list.revocations()) {
                if (!accountIds.contains(revocation.accountId())) {
                    // 계정 UUID가 틀린 목록은 다른 계정의 회수를 놓쳤다는 뜻일 수 있다.
                    issues.add(Issue.of(Code.ORPHAN_REFERENCE, "finance_revocations", id(revocation.accountId())));
                } else if (!withFinanceRow.contains(revocation.accountId())) {
                    revokedWithoutFinanceRow++;
                }
            }
        }
        return new ConversionResult(items, issues, accepted, revokedWithoutFinanceRow);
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
