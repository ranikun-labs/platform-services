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
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.VerificationReport;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 변환 결과가 원천 행과 불변식을 지키는지 검사한다(논리 모델 §5, 매핑 명세 §5 중 메모리 안에서 가능한 검사).
 *
 * <p>검사 항목: 키 유일성(이메일·로그인 ID·외부 계정, 대소문자·NFC 차이 포함), 이메일 잠금 키가 런타임 규칙과 같은지,
 * 이메일 잠금의 legacyUnverified 표식(§1.3a·§7), 시각 = floor(epoch 초)(O-14), 속성 값 일치, 외부 계정 역참조 일치,
 * 항목 수, 원천의 거부 목록 전달.
 *
 * <p>읽기만 한다. 결과 이슈에는 계정 UUID와 속성 이름만 담는다. 이메일·해시·외부 subject 값은 담지 않는다.
 * 이 클래스는 DB·AWS에 접근하지 않으며 실행 결과는 합성 데이터 시험으로만 증명된다.
 */
public final class IdentityMigrationVerifier {

    private final EmailIndexKeyer emailKeyer;
    private final RevocationSource revocations;

    /** 회수 판정은 모름으로 둔다. 수락된 Finance 계정은 검증에서 실패한다(계약 §3.19). */
    public IdentityMigrationVerifier(EmailIndexKeyer emailKeyer) {
        this(emailKeyer, IdentityFinanceEntitlement.UNKNOWN_SOURCE);
    }

    public IdentityMigrationVerifier(EmailIndexKeyer emailKeyer, RevocationSource revocations) {
        this.emailKeyer = IdentityMigrationGuards.requireRuntimeKeyer(emailKeyer);
        this.revocations = Objects.requireNonNull(revocations, "revocations");
    }

    public VerificationReport verify(Snapshot source, ConversionResult result) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(result, "result");
        List<Issue> out = new ArrayList<>(result.issues());

        Map<String, List<MigratedItem>> byKey = new TreeMap<>();
        for (MigratedItem item : result.items()) {
            byKey.computeIfAbsent(keyOf(item), k -> new ArrayList<>()).add(item);
        }
        checkDuplicates(byKey, out);

        Map<String, List<MigratedItem>> emailLocksByAccount = new HashMap<>();
        for (MigratedItem item : result.items()) {
            if (item.table() == Table.IDENTITY && "OWNER".equals(item.sk()) && item.pk().startsWith("EMAIL#")) {
                emailLocksByAccount.computeIfAbsent(String.valueOf(item.attribute("accountId")), k -> new ArrayList<>())
                        .add(item);
            }
        }

        Map<UUID, CredentialRow> credentials = new HashMap<>();
        for (CredentialRow credential : source.credentials()) {
            credentials.putIfAbsent(credential.accountId(), credential);
        }

        // 거짓 성공 방지: 결과가 원천 계정을 조용히 빠뜨리거나 원천에 없는 계정을 수락하면 실패한다.
        Set<UUID> sourceIds = new HashSet<>();
        for (AccountRow account : source.accounts()) {
            sourceIds.add(account.id());
        }
        Set<String> reportedIds = new HashSet<>();
        for (Issue issue : result.issues()) {
            reportedIds.addAll(issue.accountIds());
        }
        for (UUID accepted : result.acceptedAccountIds()) {
            if (!sourceIds.contains(accepted)) {
                out.add(Issue.of(Code.ORPHAN_REFERENCE, "acceptedAccountIds", accepted.toString()));
            }
        }
        for (AccountRow account : source.accounts()) {
            String id = account.id().toString();
            if (!result.acceptedAccountIds().contains(account.id()) && !reportedIds.contains(id)) {
                out.add(Issue.of(Code.MISSING_ITEM, "account", id));
            }
        }

        int acceptedCount = 0;
        for (AccountRow account : source.accounts()) {
            if (!result.acceptedAccountIds().contains(account.id())) {
                continue;
            }
            acceptedCount++;
            checkAccount(account, credentials.get(account.id()), byKey, emailLocksByAccount, out);
        }

        Map<UUID, Integer> financeCount = new HashMap<>();
        for (ExternalRow external : source.externals()) {
            if (IdentityFinanceEntitlement.isFinance(external) && result.acceptedAccountIds().contains(external.accountId())) {
                financeCount.merge(external.accountId(), 1, Integer::sum);
            }
        }
        for (Map.Entry<UUID, Integer> entry : financeCount.entrySet()) {
            if (entry.getValue() > 1) {
                out.add(Issue.of(Code.FINANCE_DUPLICATE, "external_identities.provider", entry.getKey().toString()));
            }
        }

        // 회수 목록은 이 검증 호출에서 한 번만 읽는다.
        RevocationList list = financeCount.isEmpty() ? null : revocations.read();
        int usableExternal = 0;
        int financeItems = 0;
        for (ExternalRow external : source.externals()) {
            if (!result.acceptedAccountIds().contains(external.accountId())) {
                continue;
            }
            if (IdentityFinanceEntitlement.isFinance(external)) {
                // Finance 자격은 외부 로그인 항목이 아니다. 회수 판정과 항목 상태를 다시 맞춰 본다.
                financeItems++;
                if (financeCount.getOrDefault(external.accountId(), 0) == 1) {
                    checkFinance(external, list, byKey, out);
                }
                continue;
            }
            // 수락 계정의 외부 계정은 검증기가 provider·subject를 다시 판정한다(변환기 판정을 그대로 믿지 않는다).
            if (!IdentityItemConverter.SUPPORTED_PROVIDER.equals(external.provider())) {
                out.add(Issue.of(Code.UNKNOWN_ENUM, "provider", external.accountId().toString()));
                continue;
            }
            if (external.providerSubject() == null || external.providerSubject().isBlank()) {
                out.add(Issue.of(Code.MISSING_VALUE, "provider_subject", external.accountId().toString()));
                continue;
            }
            usableExternal++;
            checkExternal(external, byKey, out);
        }

        checkCounts(result, acceptedCount, usableExternal, financeItems, out);
        return new VerificationReport(out);
    }

    /**
     * Finance 자격 한 건을 다시 판정한다. 판정이 모름이면 실패, 항목 상태가 판정과 다르면 실패다.
     * 판정은 주입된 {@link RevocationSource}가 낸다. 변환기의 결과를 그대로 믿지 않는다.
     */
    private static void checkFinance(ExternalRow external, RevocationList list, Map<String, List<MigratedItem>> byKey,
                                     List<Issue> out) {
        String owner = external.accountId().toString();
        if (!owner.equals(external.providerSubject())) {
            out.add(Issue.of(Code.FINANCE_SUBJECT_MISMATCH, "provider_subject", owner));
        }
        Answer answer = list.answerFor(external.accountId());
        String expectedState = IdentityFinanceEntitlement.stateOf(answer.verdict());
        if (expectedState == null) {
            out.add(Issue.of(Code.FINANCE_REVOCATION_UNKNOWN, IdentityFinanceEntitlement.SK, owner));
            return;
        }
        MigratedItem item = find(byKey, Table.IDENTITY, "ACCT#" + owner, IdentityFinanceEntitlement.SK);
        if (item == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "ENT#", owner));
            return;
        }
        checkEquals(out, owner, item, IdentityFinanceEntitlement.STATE, expectedState);
        checkEquals(out, owner, item, IdentityFinanceEntitlement.SOURCE_ATTRIBUTE, IdentityFinanceEntitlement.SOURCE);
        long micros = external.createdAtMicros();
        checkEquals(out, owner, item, IdentityFinanceEntitlement.GRANTED_AT, IdentityItemConverter.floorSeconds(micros));
        checkEquals(out, owner, item, IdentityFinanceEntitlement.GRANTED_AT_MICROS, micros);
        if (answer.verdict() == Verdict.REVOKED) {
            // 회수된 자격은 목록의 회수 시각을 가져야 한다. 시각 없는 REVOKED는 실패다.
            checkEquals(out, owner, item, IdentityFinanceEntitlement.REVOKED_AT, answer.revokedAtEpochSeconds());
        } else if (item.has(IdentityFinanceEntitlement.REVOKED_AT)) {
            // 회수되지 않은 자격에 회수 시각이 있으면 실패다.
            out.add(Issue.of(Code.ATTRIBUTE_MISMATCH, IdentityFinanceEntitlement.REVOKED_AT, owner));
        }
    }

    private void checkAccount(AccountRow account, CredentialRow credential, Map<String, List<MigratedItem>> byKey,
                              Map<String, List<MigratedItem>> emailLocksByAccount, List<Issue> out) {
        String id = account.id().toString();
        String email = DevAiEmail.normalize(account.primaryEmail()).orElse(null);
        if (email == null) {
            out.add(Issue.of(Code.INVALID_EMAIL, "primary_email", id));
            return;
        }
        if (credential == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "password_credentials", id));
            return;
        }
        // 수락 계정의 상태는 검증기가 다시 판정한다. 미매핑 상태(WITHDRAWN 등)는 결과가 수락해도 실패다.
        if (account.status() == null) {
            out.add(Issue.of(Code.MISSING_VALUE, "status", id));
        } else if (!IdentityItemConverter.MAPPED_STATUSES.contains(account.status())) {
            out.add(Issue.of(Code.UNKNOWN_ENUM, "status", id));
        }

        MigratedItem profile = find(byKey, Table.IDENTITY, "ACCT#" + id, "PROFILE");
        if (profile == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "PROFILE", id));
        } else {
            checkEquals(out, id, profile, "primaryEmail", email);
            checkTime(out, id, profile, "createdAt", account.createdAtMicros());
        }

        // 이메일 잠금: 키가 런타임 규칙(정규화 + HMAC)과 같고, 표식이 §1.3a를 따르는지 본다.
        String expectedPk = IdentityItemConverter.emailLockPk(emailKeyer, email);
        List<MigratedItem> locks = emailLocksByAccount.getOrDefault(id, List.of());
        if (locks.isEmpty()) {
            out.add(Issue.of(Code.MISSING_ITEM, "EMAIL#", id));
        }
        for (MigratedItem lock : locks) {
            if (!expectedPk.equals(lock.pk())) {
                out.add(Issue.of(Code.EMAIL_KEY_MISMATCH, "EMAIL#", id));
            }
            if (!Boolean.TRUE.equals(lock.attribute("legacyUnverified"))) {
                out.add(Issue.of(Code.LOCK_MARKER_MISSING, "legacyUnverified", id));
            }
            if (lock.has("verifiedAt") || lock.has("pendingExpiresAt")) {
                out.add(Issue.of(Code.LOCK_HAS_VERIFIED_OR_PENDING, "verifiedAt|pendingExpiresAt", id));
            }
        }

        MigratedItem cred = find(byKey, Table.IDENTITY, "ACCT#" + id, "CRED#PASSWORD");
        if (cred == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", id));
        } else {
            checkEquals(out, id, cred, "loginId", credential.loginId());
            checkEquals(out, id, cred, "passwordHash", credential.passwordHash());
            checkEquals(out, id, cred, "credentialRevision", credential.credentialRevision());
        }
        MigratedItem login = find(byKey, Table.IDENTITY, "LOGIN#" + credential.loginId(), "OWNER");
        if (login == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "LOGIN#", id));
        } else {
            checkEquals(out, id, login, "accountId", id);
        }

        MigratedItem status = find(byKey, Table.ACCOUNT_STATUS, id, null);
        if (status == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "account-status", id));
        } else {
            checkEquals(out, id, status, "accountStatus", account.status());
            checkEquals(out, id, status, "version", account.version());
            checkTime(out, id, status, "updatedAt", account.updatedAtMicros());
            if (account.devAiAccess() == null) {
                if (status.has("devAiAccess")) {
                    out.add(Issue.of(Code.ATTRIBUTE_MISMATCH, "devAiAccess", id));
                }
            } else {
                checkEquals(out, id, status, "devAiAccess", account.devAiAccess());
            }
        }
    }

    private void checkExternal(ExternalRow external, Map<String, List<MigratedItem>> byKey, List<Issue> out) {
        String owner = external.accountId().toString();
        String sk = "EXT#" + external.provider() + "#" + external.providerSubject();
        MigratedItem ownerItem = find(byKey, Table.IDENTITY, sk, "OWNER");
        if (ownerItem == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "EXT#", owner));
        } else {
            if (!owner.equals(ownerItem.attribute("accountId"))) {
                out.add(Issue.of(Code.EXT_BACKREF_MISMATCH, "accountId", owner));
            }
            checkTime(out, owner, ownerItem, "createdAt", external.createdAtMicros());
        }
        MigratedItem back = find(byKey, Table.IDENTITY, "ACCT#" + owner, sk);
        if (back == null) {
            out.add(Issue.of(Code.MISSING_ITEM, "EXT# back-reference", owner));
        } else {
            // 계정 식별은 키가 한다. accountId 속성은 있을 때만 값을 비교한다(런타임 역참조는 linkedAt만 쓴다).
            if (back.has("accountId") && !owner.equals(back.attribute("accountId"))) {
                out.add(Issue.of(Code.EXT_BACKREF_MISMATCH, "accountId", owner));
            }
            checkTime(out, owner, back, "linkedAt", external.createdAtMicros());
        }
    }

    private static void checkCounts(ConversionResult result, int acceptedCount, int usableExternal, int financeItems,
                                    List<Issue> out) {
        long identityItems = result.items().stream().filter(i -> i.table() == Table.IDENTITY).count();
        long statusItems = result.items().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS).count();
        // Finance 자격은 계정당 항목 1개다(외부 로그인의 정방향·역참조 2개와 다르다).
        if (identityItems != 4L * acceptedCount + 2L * usableExternal + financeItems) {
            out.add(Issue.of(Code.COUNT_MISMATCH, "identity", new String[0]));
        }
        if (statusItems != acceptedCount) {
            out.add(Issue.of(Code.COUNT_MISMATCH, "account-status", new String[0]));
        }
    }

    private static void checkDuplicates(Map<String, List<MigratedItem>> byKey, List<Issue> out) {
        for (Map.Entry<String, List<MigratedItem>> entry : byKey.entrySet()) {
            List<MigratedItem> items = entry.getValue();
            if (items.size() > 1) {
                TreeSet<String> ids = new TreeSet<>();
                for (MigratedItem item : items) {
                    Object accountId = item.attribute("accountId");
                    // 키 값(pk)은 EXT subject·HMAC을 담을 수 있어 보고하지 않는다. 종류 접두만 쓴다.
                    ids.add(accountId == null ? prefixOf(item) : String.valueOf(accountId));
                }
                out.add(new Issue(Code.DUPLICATE_KEY, new ArrayList<>(ids), prefixOf(items.get(0))));
            }
        }
    }

    private static void checkEquals(List<Issue> out, String id, MigratedItem item, String attribute, Object expected) {
        if (!Objects.equals(item.attribute(attribute), expected)) {
            out.add(Issue.of(Code.ATTRIBUTE_MISMATCH, attribute, id));
        }
    }

    /**
     * 초 속성은 floor(epoch 초)와 같아야 하고, 마이크로초 보조 속성은 원천 마이크로초와 같아야 한다(RPL-565).
     * 초 속성에 마이크로초를 넣거나 반올림·문자열 값을 쓰면 여전히 거부한다.
     */
    private static void checkTime(List<Issue> out, String id, MigratedItem item, String attribute, long expectedMicros) {
        long expectedSeconds = IdentityItemConverter.floorSeconds(expectedMicros);
        Object value = item.attribute(attribute);
        if (value == null) {
            out.add(Issue.of(Code.MISSING_VALUE, attribute, id));
        } else if (!(value instanceof Long seconds) || seconds != expectedSeconds) {
            out.add(Issue.of(Code.TIME_MISMATCH, attribute, id));
        }
        String preciseName = attribute + IdentityItemConverter.MICROS_SUFFIX;
        Object precise = item.attribute(preciseName);
        if (precise == null) {
            out.add(Issue.of(Code.MISSING_VALUE, preciseName, id));
        } else if (!(precise instanceof Long micros) || micros != expectedMicros) {
            out.add(Issue.of(Code.TIME_MISMATCH, preciseName, id));
        }
    }

    private static MigratedItem find(Map<String, List<MigratedItem>> byKey, Table table, String pk, String sk) {
        List<MigratedItem> items = byKey.get(table + "|" + pk + "|" + (sk == null ? "" : sk));
        return items == null ? null : items.get(0);
    }

    private static String keyOf(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + (item.sk() == null ? "" : item.sk());
    }

    /** 키 값 대신 종류 접두만 보고한다(EMAIL#, LOGIN# 등). */
    private static String prefixOf(MigratedItem item) {
        int hash = item.pk().indexOf('#');
        return hash < 0 ? item.table().name() : item.pk().substring(0, hash + 1);
    }
}
