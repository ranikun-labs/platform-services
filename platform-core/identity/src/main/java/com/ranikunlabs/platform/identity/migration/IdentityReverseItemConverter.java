package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * DynamoDB 항목 목록을 PostgreSQL 원천 모양({@link Snapshot})으로 되돌리는 순수 함수다(양방향 Migration Toolkit 1단계, 제품별 참조 구현).
 *
 * <p>정방향 {@link IdentityItemConverter}의 역함수다. 계정 하나의 항목(PROFILE·EMAIL 잠금·LOGIN·CRED·상태)과
 * 외부 계정 항목(EXT 정방향·역참조)이 모두 있어야 계정을 복원한다. 짝이 하나라도 없거나 값이 형식에 맞지 않으면
 * 그 계정은 복원하지 않고 {@link Issue}로 계정 UUID를 보고한다(fail-closed).
 *
 * <p>시각: 정방향이 쓴 마이크로초 보조 속성({@code <속성>Micros})을 읽어 원천 마이크로초를 복원한다(RPL-565).
 * 보조 속성이 없는 항목(구 형식, 또는 런타임 UpdateItem이 초 속성만 갱신하고 보조 속성을 REMOVE한 뒤의 항목)은
 * 복원할 수 없는 마이크로초를 되살리지 않고 초 × 1,000,000 마이크로초로 읽는다. 이 값은 원천 정밀도가 아니다.
 * 이메일은 정방향 정규화(trim·NFC·소문자)된 값만 받아들인다. 복원 값은 항목에 쓰인 값 그대로다.
 *
 * <p>읽기만 한다. DB·AWS에 접근하지 않으며 Spring Bean으로 등록하지 않는다. 보고에는 계정 UUID와 속성 이름·키 종류만 담는다.
 */
public final class IdentityReverseItemConverter {

    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final String ACCT = "ACCT#";
    private static final String EXT = "EXT#";
    private static final String EMAIL = "EMAIL#";
    private static final String LOGIN = "LOGIN#";

    /** 복원 결과. 문제가 하나라도 있으면 {@link #passed()}는 거짓이고, 문제 계정의 데이터는 snapshot에 없다. */
    public record ReverseResult(Snapshot snapshot, List<Issue> issues, Set<UUID> revokedFinance) {
        public ReverseResult {
            Objects.requireNonNull(snapshot, "snapshot");
            issues = List.copyOf(issues);
            revokedFinance = Set.copyOf(Objects.requireNonNull(revokedFinance, "revokedFinance"));
        }

        public boolean passed() {
            return issues.isEmpty();
        }
    }

    public ReverseResult reverse(List<MigratedItem> items) {
        Objects.requireNonNull(items, "items");
        List<Issue> issues = new ArrayList<>();
        Set<String> excluded = new TreeSet<>();

        // 1. 같은 키가 둘 이상이면 DUPLICATE_KEY. 키의 주인 계정은 복원에서 뺀다.
        Map<String, List<MigratedItem>> byKey = new TreeMap<>();
        for (MigratedItem item : items) {
            byKey.computeIfAbsent(keyOf(item), k -> new ArrayList<>()).add(item);
        }
        for (List<MigratedItem> same : byKey.values()) {
            if (same.size() < 2) {
                continue;
            }
            TreeSet<String> ids = new TreeSet<>();
            for (MigratedItem item : same) {
                String owner = ownerIdOf(item);
                if (owner != null) {
                    ids.add(owner);
                    excluded.add(owner);
                } else {
                    ids.add(prefixOf(item));
                }
            }
            issues.add(new Issue(Code.DUPLICATE_KEY, new ArrayList<>(ids), prefixOf(same.get(0))));
        }

        // 2. 항목을 종류별로 나눈다. 알 수 없는 모양은 항목 수 불일치로 보고한다.
        Map<String, MigratedItem> profiles = new TreeMap<>();
        Map<String, MigratedItem> credentials = new TreeMap<>();
        Map<String, MigratedItem> statuses = new TreeMap<>();
        Map<String, MigratedItem> logins = new TreeMap<>();
        Map<String, MigratedItem> entitlements = new TreeMap<>();
        Map<String, Long> financeGranted = new TreeMap<>();
        Map<String, Long> financeRevoked = new TreeMap<>();
        Set<String> emailLockOwners = new HashSet<>();
        List<MigratedItem> externalOwners = new ArrayList<>();
        List<MigratedItem> backrefs = new ArrayList<>();
        for (MigratedItem item : items) {
            if (item.table() == Table.ACCOUNT_STATUS) {
                String id = uuidOrReport(item.pk(), "accountId", issues);
                if (id != null) {
                    statuses.putIfAbsent(id, item);
                }
                continue;
            }
            if (item.table() != Table.IDENTITY) {
                issues.add(Issue.of(Code.COUNT_MISMATCH, "unexpected_item"));
                continue;
            }
            String pk = item.pk();
            String sk = item.sk();
            if (pk.startsWith(ACCT) && "PROFILE".equals(sk)) {
                String id = uuidOrReport(pk.substring(ACCT.length()), "accountId", issues);
                if (id != null) {
                    profiles.putIfAbsent(id, item);
                }
            } else if (pk.startsWith(ACCT) && "CRED#PASSWORD".equals(sk)) {
                String id = uuidOrReport(pk.substring(ACCT.length()), "accountId", issues);
                if (id != null) {
                    credentials.putIfAbsent(id, item);
                }
            } else if (pk.startsWith(ACCT) && IdentityFinanceEntitlement.SK.equals(sk)) {
                String id = uuidOrReport(pk.substring(ACCT.length()), "accountId", issues);
                if (id != null) {
                    entitlements.putIfAbsent(id, item);
                }
            } else if (pk.startsWith(ACCT) && sk != null && sk.startsWith(EXT)) {
                backrefs.add(item);
            } else if (pk.startsWith(EXT) && "OWNER".equals(sk)) {
                externalOwners.add(item);
            } else if (pk.startsWith(EMAIL) && "OWNER".equals(sk) && item.attribute("accountId") instanceof String accountId) {
                emailLockOwners.add(accountId);
            } else if (pk.startsWith(LOGIN) && "OWNER".equals(sk)) {
                logins.putIfAbsent(pk, item);
            } else {
                issues.add(Issue.of(Code.COUNT_MISMATCH, "unexpected_item"));
            }
        }

        Set<String> knownIds = new TreeSet<>();
        knownIds.addAll(profiles.keySet());
        knownIds.addAll(credentials.keySet());
        knownIds.addAll(statuses.keySet());

        // 3. 계정별로 짝을 맞춘다. 하나라도 어긋나면 그 계정은 복원하지 않는다.
        List<AccountRow> accounts = new ArrayList<>();
        List<CredentialRow> creds = new ArrayList<>();
        for (String id : knownIds) {
            if (excluded.contains(id)) {
                continue;
            }
            List<Issue> own = new ArrayList<>();
            MigratedItem profile = profiles.get(id);
            MigratedItem status = statuses.get(id);
            MigratedItem cred = credentials.get(id);
            if (profile == null) {
                own.add(Issue.of(Code.MISSING_ITEM, "PROFILE", id));
            }
            if (status == null) {
                own.add(Issue.of(Code.MISSING_ITEM, "account-status", id));
            }
            if (cred == null) {
                own.add(Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", id));
            }
            if (!emailLockOwners.contains(id)) {
                own.add(Issue.of(Code.MISSING_ITEM, "EMAIL#", id));
            }

            String email = null;
            Long createdAtMicros = null;
            if (profile != null) {
                email = stringAttr(profile, "primaryEmail", id, own);
                if (email != null && DevAiEmail.normalize(email).filter(email::equals).isEmpty()) {
                    own.add(Issue.of(Code.INVALID_VALUE, "primaryEmail", id));
                }
                createdAtMicros = microsAttr(profile, "createdAt", id, own);
            }

            String accountStatus = null;
            Long version = null;
            Long updatedAtMicros = null;
            String devAiAccess = null;
            if (status != null) {
                accountStatus = stringAttr(status, "accountStatus", id, own);
                version = longAttr(status, "version", id, own);
                updatedAtMicros = microsAttr(status, "updatedAt", id, own);
                if (status.has("devAiAccess")) {
                    devAiAccess = stringAttr(status, "devAiAccess", id, own);
                }
            }

            String loginId = null;
            String passwordHash = null;
            Long credentialRevision = null;
            if (cred != null) {
                loginId = stringAttr(cred, "loginId", id, own);
                passwordHash = stringAttr(cred, "passwordHash", id, own);
                credentialRevision = longAttr(cred, "credentialRevision", id, own);
                if (loginId != null && !loginOwnedBy(logins, loginId, id)) {
                    own.add(Issue.of(Code.MISSING_ITEM, "LOGIN#", id));
                }
            }

            // Finance 자격(명세 §1.2b 절차 2): GRANTED는 외부 행으로 되돌린다. REVOKED는 외부 행을 만들지 않고
            // 회수 계정으로 따로 보고한다. 자격을 되살리지 않는다. 형식이 틀리면 실패하고 계정을 제외한다.
            MigratedItem entitlement = entitlements.get(id);
            if (entitlement != null) {
                String state = stringAttr(entitlement, IdentityFinanceEntitlement.STATE, id, own);
                Long grantedMicros = microsAttr(entitlement, IdentityFinanceEntitlement.GRANTED_AT, id, own);
                String source = stringAttr(entitlement, IdentityFinanceEntitlement.SOURCE_ATTRIBUTE, id, own);
                if (source != null && !IdentityFinanceEntitlement.SOURCE.equals(source)) {
                    own.add(Issue.of(Code.INVALID_VALUE, IdentityFinanceEntitlement.SOURCE_ATTRIBUTE, id));
                }
                if (state == null) {
                    // 값 없음은 위에서 이미 보고했다.
                } else if (IdentityFinanceEntitlement.STATE_GRANTED.equals(state)) {
                    if (entitlement.has(IdentityFinanceEntitlement.REVOKED_AT)) {
                        own.add(Issue.of(Code.INVALID_VALUE, IdentityFinanceEntitlement.REVOKED_AT, id));
                    }
                    if (grantedMicros != null) {
                        financeGranted.put(id, grantedMicros);
                    }
                } else if (IdentityFinanceEntitlement.STATE_REVOKED.equals(state)) {
                    Long revokedAt = longAttr(entitlement, IdentityFinanceEntitlement.REVOKED_AT, id, own);
                    if (revokedAt != null) {
                        financeRevoked.put(id, revokedAt);
                    }
                } else {
                    own.add(Issue.of(Code.UNKNOWN_ENUM, IdentityFinanceEntitlement.STATE, id));
                }
            }

            if (!own.isEmpty()) {
                issues.addAll(own);
                excluded.add(id);
                continue;
            }
            // 위 검사에서 null이면 이미 own에 문제가 쌓였으므로 여기서 값은 모두 채워져 있다.
            UUID uuid = UUID.fromString(id);
            accounts.add(new AccountRow(uuid, accountStatus, email, createdAtMicros, updatedAtMicros, version,
                    devAiAccess));
            creds.add(new CredentialRow(uuid, loginId, passwordHash, credentialRevision));
        }

        // 4. 외부 계정: 정방향 항목(EXT#<provider>#<subject>/OWNER)과 역참조(ACCT#<id>/EXT#...)가 짝을 이뤄야 한다.
        List<ExternalRow> externals = new ArrayList<>();
        Set<String> ownerKeys = new HashSet<>();
        for (MigratedItem owner : externalOwners) {
            String id = owner.attribute("accountId") instanceof String raw && UUID_FORMAT.matcher(raw).matches() ? raw : null;
            if (id == null) {
                issues.add(Issue.of(Code.INVALID_VALUE, "accountId"));
                continue;
            }
            ownerKeys.add(owner.pk() + "|" + id);
            if (excluded.contains(id)) {
                continue;
            }
            if (!knownIds.contains(id)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "external_identities.account_id", id));
                continue;
            }
            String rest = owner.pk().substring(EXT.length());
            int cut = rest.indexOf('#');
            if (cut <= 0 || cut == rest.length() - 1) {
                issues.add(Issue.of(Code.INVALID_VALUE, "provider_subject", id));
                continue;
            }
            String provider = rest.substring(0, cut);
            String subject = rest.substring(cut + 1);
            if (!IdentityItemConverter.SUPPORTED_PROVIDER.equals(provider)) {
                issues.add(Issue.of(Code.UNKNOWN_ENUM, "provider", id));
                continue;
            }
            if (backrefs.stream().noneMatch(b -> b.pk().equals(ACCT + id) && owner.pk().equals(b.sk()))) {
                issues.add(Issue.of(Code.MISSING_ITEM, "EXT# back-reference", id));
                continue;
            }
            List<Issue> own = new ArrayList<>();
            Long createdAtMicros = microsAttr(owner, "createdAt", id, own);
            if (!own.isEmpty()) {
                issues.addAll(own);
                continue;
            }
            externals.add(new ExternalRow(UUID.fromString(id), provider, subject, createdAtMicros));
        }
        // 역참조 쪽에서만 보이는 짝 없는 항목(정방향 항목이 없는 역참조)도 보고한다.
        for (MigratedItem back : backrefs) {
            String raw = back.pk().substring(ACCT.length());
            if (!UUID_FORMAT.matcher(raw).matches()) {
                issues.add(Issue.of(Code.INVALID_VALUE, "accountId"));
                continue;
            }
            if (excluded.contains(raw) || ownerKeys.contains(back.sk() + "|" + raw)) {
                continue;
            }
            if (knownIds.contains(raw)) {
                issues.add(Issue.of(Code.MISSING_ITEM, "EXT# owner", raw));
            } else {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "external_identities.account_id", raw));
            }
        }
        // Finance 자격: 계정에 자격 항목이 있고 GRANTED면 원천 외부 행(provider = finance-reference)으로 되돌린다.
        for (String id : entitlements.keySet()) {
            if (!knownIds.contains(id) && !excluded.contains(id)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "finance_entitlement.account_id", id));
            }
        }
        Set<UUID> revokedFinance = new HashSet<>();
        for (AccountRow account : accounts) {
            Long micros = financeGranted.get(account.id().toString());
            if (micros != null) {
                externals.add(new ExternalRow(account.id(), IdentityFinanceEntitlement.PROVIDER,
                        account.id().toString(), micros));
            }
            if (financeRevoked.containsKey(account.id().toString())) {
                revokedFinance.add(account.id());
            }
        }
        externals.sort(Comparator.comparing((ExternalRow e) -> e.accountId().toString())
                .thenComparing(ExternalRow::provider)
                .thenComparing(ExternalRow::providerSubject));

        return new ReverseResult(new Snapshot(accounts, creds, externals), issues, revokedFinance);
    }

    private static boolean loginOwnedBy(Map<String, MigratedItem> logins, String loginId, String id) {
        MigratedItem login = logins.get(LOGIN + loginId);
        return login != null && id.equals(login.attribute("accountId"));
    }

    /** 값이 없으면 MISSING_VALUE, 문자열이 아니면 INVALID_VALUE를 쌓고 null을 돌려준다. */
    private static String stringAttr(MigratedItem item, String attr, String id, List<Issue> own) {
        Object value = item.attribute(attr);
        if (value == null) {
            own.add(Issue.of(Code.MISSING_VALUE, attr, id));
            return null;
        }
        if (!(value instanceof String text)) {
            own.add(Issue.of(Code.INVALID_VALUE, attr, id));
            return null;
        }
        return text;
    }

    private static Long longAttr(MigratedItem item, String attr, String id, List<Issue> own) {
        Object value = item.attribute(attr);
        if (value == null) {
            own.add(Issue.of(Code.MISSING_VALUE, attr, id));
            return null;
        }
        if (!(value instanceof Long number)) {
            own.add(Issue.of(Code.INVALID_VALUE, attr, id));
            return null;
        }
        return number;
    }

    /**
     * 시각 속성을 마이크로초로 읽는다(RPL-565).
     *
     * <p>마이크로초 보조 속성({@code <attr>Micros})이 있으면 그 값을 쓰되, 초 속성의 floor와 같아야 한다(불일치 TIME_MISMATCH).
     * 보조 속성이 없으면 구 형식 항목이다. 손실된 마이크로초는 복원할 수 없으므로 초 × 10^6으로 읽는다(하위 호환).
     * 문자열·Integer 등 다른 형식과 곱셈 overflow는 각각 TIME_MISMATCH·INVALID_VALUE다.
     */
    private static Long microsAttr(MigratedItem item, String attr, String id, List<Issue> own) {
        Object value = item.attribute(attr);
        if (value == null) {
            own.add(Issue.of(Code.MISSING_VALUE, attr, id));
            return null;
        }
        if (!(value instanceof Long seconds)) {
            own.add(Issue.of(Code.TIME_MISMATCH, attr, id));
            return null;
        }
        Object precise = item.attribute(attr + IdentityItemConverter.MICROS_SUFFIX);
        if (precise != null) {
            if (!(precise instanceof Long micros)
                    || Math.floorDiv(micros, IdentityItemConverter.MICROS_PER_SECOND) != seconds) {
                own.add(Issue.of(Code.TIME_MISMATCH, attr, id));
                return null;
            }
            return micros;
        }
        try {
            return Math.multiplyExact(seconds, IdentityItemConverter.MICROS_PER_SECOND);
        } catch (ArithmeticException overflow) {
            own.add(Issue.of(Code.INVALID_VALUE, attr, id));
            return null;
        }
    }

    /** 키 값이 UUID 형식이면 그대로, 아니면 INVALID_VALUE를 보고하고 null을 돌려준다. 잘못된 값은 보고에 싣지 않는다. */
    private static String uuidOrReport(String raw, String attr, List<Issue> issues) {
        if (raw != null && UUID_FORMAT.matcher(raw).matches()) {
            return raw;
        }
        issues.add(Issue.of(Code.INVALID_VALUE, attr));
        return null;
    }

    /** 항목의 계정 UUID. UUID 형식이 아니면 null이다(보고에는 종류 접두만 쓴다). */
    private static String ownerIdOf(MigratedItem item) {
        String candidate = null;
        if (item.table() == Table.ACCOUNT_STATUS) {
            candidate = item.pk();
        } else if (item.pk().startsWith(ACCT)) {
            candidate = item.pk().substring(ACCT.length());
        } else if (item.attribute("accountId") instanceof String accountId) {
            candidate = accountId;
        }
        return candidate != null && UUID_FORMAT.matcher(candidate).matches() ? candidate : null;
    }

    private static String keyOf(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + (item.sk() == null ? "" : item.sk());
    }

    /** 키 값 대신 종류 접두만 쓴다(EXT#, EMAIL# 등). 외부 subject·HMAC 값이 보고에 들어가지 않게 한다. */
    private static String prefixOf(MigratedItem item) {
        int hash = item.pk().indexOf('#');
        return hash < 0 ? item.table().name() : item.pk().substring(0, hash + 1);
    }
}
