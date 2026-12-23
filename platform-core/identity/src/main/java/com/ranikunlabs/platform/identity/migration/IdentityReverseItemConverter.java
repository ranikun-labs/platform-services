package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.Revocation;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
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
 * <p>런타임이 쓴 항목도 받는다(RPL-562). 종류별 처리는 {@link IdentityItemKind} 한 곳에서 정한다. 모르는 종류나 끝나지 않은
 * 회수가 하나라도 있으면 아무 계정도 되돌리지 않는다. 버린 종류는 {@link ReverseResult#kinds()}에, 되돌리지 못한 값은
 * {@link ReverseResult#losses()}에 건수로 남긴다. 런타임에서만 생기는 두 모양도 되돌린다.
 * <ul>
 *   <li>Google로만 가입한 계정: 비밀번호 자격 없이 되돌린다(Aurora의 password_credentials 행은 필수가 아니다).</li>
 *   <li>인증 전에 이메일이 다른 가입으로 넘어간 INACTIVE 계정: INACTIVE 그대로 되돌린다.</li>
 * </ul>
 * 차단·회수 상태를 대상 스키마에 담을 수 없으면 실패로 끝낸다. 회수가 유지된다고 확인되지 않은 실행은 성공으로 끝나지 않는다.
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
    /** 키의 나머지가 계정 UUID인 접두. */
    private static final List<String> ACCOUNT_KEYED = List.of(ACCT, "GSESS#", "REVOKE_PENDING#", "GRANT_PENDING#");

    /** 이 변환기가 아는 마지막 Identity 스키마 버전(V6). 새 버전은 뜻을 확인하고 올린다. */
    static final int LATEST_SCHEMA_VERSION = 6;
    private static final int CREDENTIAL_REVISION_SINCE = 3;
    private static final int ACCOUNT_LIFECYCLE_SINCE = 4;
    private static final int DEV_AI_ACCESS_SINCE = 5;

    /** 되돌리는 항목마다 아는 속성. 여기에 없는 속성이 있으면 그 계정은 되돌리지 않는다. */
    private static final Map<IdentityItemKind, Set<String>> KNOWN_ATTRIBUTES = Map.of(
            IdentityItemKind.PROFILE, Set.of("primaryEmail", "createdAt", "createdAtMicros", "schemaVersion"),
            IdentityItemKind.ACCOUNT_STATUS, Set.of("accountId", "accountStatus", "version", "updatedAt",
                    "updatedAtMicros", "devAiAccess", "revokedAfter", "mcpRevokedAfter"),
            IdentityItemKind.PASSWORD_CREDENTIAL, Set.of("loginId", "passwordHash", "credentialRevision"),
            IdentityItemKind.LOGIN_LOCK, Set.of("accountId"),
            IdentityItemKind.EMAIL_LOCK, Set.of("accountId", "verifiedAt", "pendingExpiresAt", "legacyUnverified",
                    "schemaVersion"),
            IdentityItemKind.EXTERNAL_OWNER, Set.of("accountId", "createdAt", "createdAtMicros"),
            IdentityItemKind.EXTERNAL_BACKREF, Set.of("linkedAt", "linkedAtMicros"),
            IdentityItemKind.FINANCE_ENTITLEMENT, Set.of("state", "grantedAt", "grantedAtMicros", "source"));

    /**
     * 되돌릴 데이터베이스와 회수 마커의 상태. 셋 다 반드시 정해서 넘긴다. 기본값은 없다.
     *
     * <p>이 값은 호출자의 선언일 뿐이다. 변환기는 순수 함수라 실제 테이블을 볼 수 없다. 실행 절차가 실제 데이터베이스와
     * account_status 테이블을 읽어 선언이 맞는지 확인해야 하고, 확인하기 전에는 쓰기를 열지 않는다.
     *
     * @param schemaVersion 실제로 적용된 Identity 마이그레이션 버전. 모르는 버전은 받지 않는다
     * @param markers       회수 마커를 지키는 방식
     * @param existingRows  이미 들어 있는 행
     */
    public record Target(int schemaVersion, RevocationMarkers markers, ExistingRows existingRows) {
        public Target {
            if (schemaVersion < 1 || schemaVersion > LATEST_SCHEMA_VERSION) {
                throw new IllegalArgumentException("unknown identity schema version: " + schemaVersion);
            }
            Objects.requireNonNull(markers, "markers");
            Objects.requireNonNull(existingRows, "existingRows");
        }
    }

    /**
     * 회수 마커(revokedAfter·mcpRevokedAfter)를 되돌린 뒤 어떻게 지키는지. Aurora에는 담을 열이 없으므로
     * 되돌린 뒤에도 account_status 테이블이 마커를 가지고 있어야 한다.
     */
    public enum RevocationMarkers {
        /** 기존 account_status 테이블과 두 마커를 지우거나 낮추지 않고 그대로 쓴다. */
        EXISTING_TABLE_PRESERVED,
        /** 테이블을 새로 만들었고, 상태 행이 있는 모든 계정의 두 마커를 규칙대로 올리는 일을 마쳤다. */
        NEW_TABLE_MARKERS_RAISED,
        /** 확인하지 못했다. 사전 점검으로만 쓰며 성공으로 끝나지 않는다({@link Outcome#PRECHECK_ONLY}). */
        NOT_CONFIRMED
    }

    /** 되돌릴 데이터베이스에 이미 들어 있는 행. "비어 있음"과 "전체 목록"을 구분해 빠뜨린 목록이 빈 목록처럼 보이지 않게 한다. */
    public sealed interface ExistingRows {

        /** platform_accounts와 password_credentials와 external_identities가 모두 비어 있음을 확인했다. */
        record ConfirmedEmpty() implements ExistingRows {
        }

        /**
         * 이미 있는 모든 행. 일부만 넘기면 안 된다. 둘 다 비어 있으면 {@link ConfirmedEmpty}를 써야 한다.
         *
         * @param allAccountIds  platform_accounts의 모든 계정
         * @param allCredentials password_credentials의 모든 행. V3 트리거는 비밀번호가 바뀌는 UPDATE의 재발급 번호를 "기존 + 1"로
         *                       정하고, 번호가 줄어드는 UPDATE를 거부한다. 그래서 맞출 수 있는지 먼저 본다
         * @param allFinanceRows external_identities의 모든 finance-reference 행. Aurora는 이 행이 있으면 자격이 있다고 읽으므로,
         *                       되돌린 결과에 없는 행이 남아 있으면 실패로 보고한다. 행을 지우지는 않는다
         */
        record AllRows(Set<UUID> allAccountIds, List<CredentialRow> allCredentials,
                       List<ExternalRow> allFinanceRows) implements ExistingRows {
            public AllRows {
                allAccountIds = Set.copyOf(allAccountIds);
                allCredentials = List.copyOf(allCredentials);
                allFinanceRows = List.copyOf(allFinanceRows);
                if (allAccountIds.isEmpty()) {
                    throw new IllegalArgumentException("no existing accounts: confirm the tables are empty instead");
                }
                for (CredentialRow row : allCredentials) {
                    // password_credentials.account_id는 외래 키다. 계정이 없으면 목록이 덜 온 것이다.
                    if (!allAccountIds.contains(row.accountId())) {
                        throw new IllegalArgumentException("existing accounts are incomplete");
                    }
                }
                for (ExternalRow row : allFinanceRows) {
                    if (!FinanceEntitlement.isFinance(row) || !allAccountIds.contains(row.accountId())) {
                        throw new IllegalArgumentException("existing finance rows are not usable");
                    }
                }
            }
        }
    }

    /** 되돌리지 못한 값. 개별 값이 아니라 종류와 건수만 보고한다. */
    public enum Loss {
        /** 이메일 인증 완료 시각. Aurora에 열이 없다. */
        EMAIL_VERIFIED_AT,
        /** 인증 전 가입의 만료 시각. Aurora에 열이 없다. */
        EMAIL_PENDING_EXPIRES_AT,
        /** 이메일이 다른 가입으로 넘어갔다는 사실. 되돌린 두 계정은 같은 primary_email을 가진다. */
        EMAIL_TAKEN_OVER,
        /** 전체 회수 기준 시각. Aurora에 열이 없어 account_status 테이블에만 남는다. */
        REVOKED_AFTER,
        /** Dev AI 회수 기준 시각. Aurora에 열이 없어 account_status 테이블에만 남는다. */
        MCP_REVOKED_AFTER,
        /** password_credentials의 created_at·updated_at. DynamoDB에 값이 없어 적재할 때 따로 정해야 한다. */
        CREDENTIAL_TIMESTAMPS,
        /** external_identities의 updated_at·email_snapshot. DynamoDB에 값이 없어 적재할 때 따로 정해야 한다. */
        EXTERNAL_COLUMNS
    }

    /** 전체 결과. 성공은 {@link #PASSED} 하나뿐이다. */
    public enum Outcome {
        /** 문제가 없고 마커를 지키는 방식도 확인됐다. */
        PASSED,
        /** 찾은 문제는 없지만 마커를 지키는 방식을 확인하지 못했다. 성공이 아니다. 이 결과로 적재하거나 쓰기를 열지 않는다. */
        PRECHECK_ONLY,
        /** 문제가 하나 이상 있다. 마커 확인 여부와 상관없다. */
        FAILED
    }

    /**
     * 복원 결과. 문제가 하나라도 있거나 마커를 지키는 방식을 확인하지 못했으면 {@link #passed()}는 거짓이다.
     * 문제 계정의 데이터는 snapshot에 없다.
     *
     * @param markers 호출자가 선언한 마커 처리 방식. 전체 결과를 정하는 데 쓴다
     * @param kinds  입력 항목의 종류별 건수. 합은 입력 항목 수와 같다. 버린 종류와 멈춘 종류도 들어 있다
     * @param losses 되돌리지 못한 값의 종류별 건수
     * @param financeRevocations 회수된 Finance 자격의 목록. 하나라도 있으면 실패다. 이 목록을 보존하는 일은 호출자의 책임이다
     * @param targetOnlyAccounts 되돌릴 데이터베이스에만 있고 입력에 없는 계정 수. 0이 아니면 실패다
     */
    public record ReverseResult(RevocationMarkers markers, Snapshot snapshot, List<Issue> issues,
                                Map<IdentityItemKind, Integer> kinds, Map<Loss, Integer> losses,
                                List<Revocation> financeRevocations, int targetOnlyAccounts) {
        public ReverseResult {
            Objects.requireNonNull(markers, "markers");
            Objects.requireNonNull(snapshot, "snapshot");
            issues = List.copyOf(issues);
            financeRevocations = List.copyOf(financeRevocations);
            kinds = Collections.unmodifiableMap(new TreeMap<>(kinds));
            losses = Collections.unmodifiableMap(new TreeMap<>(losses));
        }

        public Outcome outcome() {
            if (!issues.isEmpty()) {
                return Outcome.FAILED;
            }
            return markers == RevocationMarkers.NOT_CONFIRMED ? Outcome.PRECHECK_ONLY : Outcome.PASSED;
        }

        public boolean passed() {
            return outcome() == Outcome.PASSED;
        }
    }

    /**
     * @param revocationList 확인한 회수 목록. 확인하지 못했거나, 목록의 계정이 GRANTED로 들어오면(회수 전 백업을 복원한 경우 등)
     *                       아무 계정도 되돌리지 않는다
     */
    public ReverseResult reverse(List<MigratedItem> items, Target target, RevocationList revocationList) {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(revocationList, "revocationList");
        List<Issue> issues = new ArrayList<>();
        Map<Loss, Integer> losses = new EnumMap<>(Loss.class);

        // 0. 종류를 먼저 센다. 멈추는 종류가 하나라도 있으면 아무 계정도 되돌리지 않고 종류와 건수만 보고한다.
        Map<IdentityItemKind, Integer> kinds = new EnumMap<>(IdentityItemKind.class);
        for (MigratedItem item : items) {
            kinds.merge(IdentityItemKind.of(item), 1, Integer::sum);
        }
        for (IdentityItemKind kind : kinds.keySet()) {
            if (kind.disposition() == IdentityItemKind.Disposition.STOP) {
                issues.add(stopIssue(kind));
            }
        }
        checkRevocationList(items, revocationList, issues);
        boolean stop = !issues.isEmpty();
        List<Revocation> financeRevocations = financeRevocations(items, issues);
        Map<UUID, CredentialRow> existingCredentials = new HashMap<>();
        int targetOnly = 0;
        if (target.existingRows() instanceof ExistingRows.AllRows rows) {
            rows.allCredentials().forEach(row -> existingCredentials.put(row.accountId(), row));
            targetOnly = countTargetOnly(items, rows.allAccountIds());
        }
        if (targetOnly > 0) {
            issues.add(Issue.of(Code.TARGET_ONLY_ACCOUNT, "platform_accounts"));
        }
        if (stop) {
            return new ReverseResult(target.markers(), new Snapshot(List.of(), List.of(), List.of()), issues, kinds, losses,
                    financeRevocations, targetOnly);
        }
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

        // 2. 되돌릴 항목을 종류별로 나눈다. 버리는 종류는 위에서 센 건수로만 남는다.
        Map<String, MigratedItem> profiles = new TreeMap<>();
        Map<String, MigratedItem> credentials = new TreeMap<>();
        Map<String, MigratedItem> statuses = new TreeMap<>();
        Map<String, MigratedItem> logins = new TreeMap<>();
        Map<String, MigratedItem> emailLocks = new TreeMap<>();
        List<MigratedItem> discarded = new ArrayList<>();
        List<MigratedItem> externalOwners = new ArrayList<>();
        List<MigratedItem> backrefs = new ArrayList<>();
        List<MigratedItem> entitlements = new ArrayList<>();
        for (MigratedItem item : items) {
            IdentityItemKind kind = IdentityItemKind.of(item);
            String owner = ownerIdOf(item);
            if (kind.disposition() == IdentityItemKind.Disposition.RESTORED
                    && !knownShape(item, kind, owner, issues) && owner != null) {
                excluded.add(owner);
            }
            switch (kind) {
                case ACCOUNT_STATUS -> putByAccount(statuses, item, issues);
                case PROFILE -> putByAccount(profiles, item, issues);
                case PASSWORD_CREDENTIAL -> putByAccount(credentials, item, issues);
                case EXTERNAL_BACKREF -> backrefs.add(item);
                case EXTERNAL_OWNER -> externalOwners.add(item);
                case FINANCE_ENTITLEMENT -> entitlements.add(item);
                case LOGIN_LOCK -> logins.putIfAbsent(item.pk(), item);
                case EMAIL_LOCK -> {
                    if (owner == null) {
                        issues.add(Issue.of(Code.INVALID_VALUE, EMAIL));
                    } else if (emailLocks.putIfAbsent(owner, item) != null
                            && !emailLocks.get(owner).pk().equals(item.pk())) {
                        // 한 계정이 이메일 잠금을 둘 이상 가지면 어느 쪽이 맞는지 정할 수 없다.
                        issues.add(Issue.of(Code.DUPLICATE_KEY, EMAIL, owner));
                        excluded.add(owner);
                    }
                }
                default -> discarded.add(item);
            }
        }

        Set<String> knownIds = new TreeSet<>();
        knownIds.addAll(profiles.keySet());
        knownIds.addAll(credentials.keySet());
        knownIds.addAll(statuses.keySet());

        // 계정이 없는 잠금·세션·감사 항목은 입력이 덜 왔다는 뜻이다. 버리는 종류라도 넘어가지 않는다.
        Set<String> loginOwners = new HashSet<>();
        for (MigratedItem login : logins.values()) {
            loginOwners.add(ownerIdOf(login));
            requireKnownOwner(login, LOGIN, knownIds, issues);
        }
        emailLocks.values().forEach(lock -> requireKnownOwner(lock, EMAIL, knownIds, issues));
        for (MigratedItem item : discarded) {
            if (accountKeyed(item) || item.has("accountId")) {
                requireKnownOwner(item, IdentityItemKind.of(item).name(), knownIds, issues);
            }
        }
        Set<String> externalAccounts = new HashSet<>();
        externalOwners.forEach(external -> externalAccounts.add(ownerIdOf(external)));
        // 잠금을 가진 계정들의 이메일. 잠금을 잃은 INACTIVE 계정의 이메일이 여기에 있으면 다른 가입으로 넘어간 것이다.
        Set<Object> lockedEmails = new HashSet<>();
        for (String id : emailLocks.keySet()) {
            if (profiles.containsKey(id)) {
                lockedEmails.add(profiles.get(id).attribute("primaryEmail"));
            }
        }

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
            // 비밀번호 자격이 원래 없는 계정은 Google 가입뿐이다. Google 가입의 이메일 잠금은 처음부터 인증돼 있고 만료 시각이 없다.
            // 이메일 가입은 인증한 뒤에도 만료 시각이 남으므로, 자격과 로그인 ID 잠금이 함께 빠져도 구분된다.
            MigratedItem emailLock = emailLocks.get(id);
            boolean googleOnly = externalAccounts.contains(id) && !loginOwners.contains(id)
                    && emailLock != null && emailLock.has("verifiedAt") && !emailLock.has("pendingExpiresAt")
                    && !emailLock.has("legacyUnverified");
            if (cred == null && !googleOnly) {
                own.add(Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", id));
            }
            if (cred == null && existingCredentials.containsKey(UUID.fromString(id))) {
                own.add(Issue.of(Code.TARGET_CREDENTIAL_CONFLICT, "password_credentials", id));
            }
            boolean emailTakenOver = emailLock == null && profile != null && status != null
                    && "INACTIVE".equals(status.attribute("accountStatus"))
                    && lockedEmails.contains(profile.attribute("primaryEmail"));
            if (emailLock == null && !emailTakenOver) {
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
                accountStatus = enumAttr(status, "accountStatus", IdentityItemConverter.MAPPED_STATUSES, id, own);
                version = nonNegativeAttr(status, "version", id, own);
                updatedAtMicros = microsAttr(status, "updatedAt", id, own);
                if (status.has("devAiAccess")) {
                    devAiAccess = enumAttr(status, "devAiAccess", IdentityItemConverter.DEV_AI_ACCESS_VALUES, id, own);
                }
                checkRevocation(status, accountStatus, devAiAccess, target.markers(), id, own);
            }

            String loginId = null;
            String passwordHash = null;
            Long credentialRevision = null;
            if (cred != null) {
                loginId = stringAttr(cred, "loginId", id, own);
                passwordHash = stringAttr(cred, "passwordHash", id, own);
                credentialRevision = nonNegativeAttr(cred, "credentialRevision", id, own);
                if (loginId != null && !loginOwnedBy(logins, loginId, id)) {
                    own.add(Issue.of(Code.MISSING_ITEM, "LOGIN#", id));
                }
                String loginPk = LOGIN + loginId;
                if (logins.values().stream().anyMatch(l -> id.equals(ownerIdOf(l)) && !loginPk.equals(l.pk()))) {
                    own.add(Issue.of(Code.ATTRIBUTE_MISMATCH, LOGIN, id));
                }
            }
            checkTargetSchema(target.schemaVersion(), accountStatus, version, devAiAccess, credentialRevision, id, own);
            if (target.schemaVersion() >= CREDENTIAL_REVISION_SINCE && passwordHash != null && credentialRevision != null
                    && !revisionReachable(existingCredentials.get(UUID.fromString(id)), passwordHash, credentialRevision)) {
                own.add(Issue.of(Code.CREDENTIAL_REVISION_CONFLICT, "credentialRevision", id));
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
            if (cred != null) {
                creds.add(new CredentialRow(uuid, loginId, passwordHash, credentialRevision));
            }
            countLoss(losses, Loss.CREDENTIAL_TIMESTAMPS, cred != null);
            countLoss(losses, Loss.EMAIL_TAKEN_OVER, emailTakenOver);
            countLoss(losses, Loss.EMAIL_VERIFIED_AT, emailLock != null && emailLock.has("verifiedAt"));
            countLoss(losses, Loss.EMAIL_PENDING_EXPIRES_AT, emailLock != null && emailLock.has("pendingExpiresAt"));
            countLoss(losses, Loss.REVOKED_AFTER, status.has("revokedAfter"));
            countLoss(losses, Loss.MCP_REVOKED_AFTER, status.has("mcpRevokedAfter"));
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
            countLoss(losses, Loss.EXTERNAL_COLUMNS, true);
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
        // 5. Finance 이용 자격: 회수된 적이 없는 GRANTED만 여기까지 온다. subject는 계정 UUID다(매핑 명세 §1.2b).
        for (MigratedItem entitlement : entitlements) {
            String id = ownerIdOf(entitlement);
            if (id == null) {
                issues.add(Issue.of(Code.INVALID_VALUE, FinanceEntitlement.SK));
                continue;
            }
            if (excluded.contains(id)) {
                continue;
            }
            if (!knownIds.contains(id)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, FinanceEntitlement.SK, id));
                continue;
            }
            List<Issue> own = new ArrayList<>();
            // 이전한 행의 출처만 안다. 새 부여의 출처는 계약이 정한 뒤에 추가한다.
            enumAttr(entitlement, "source", Set.of(FinanceEntitlement.MIGRATED_SOURCE), id, own);
            Long grantedAtMicros = microsAttr(entitlement, "grantedAt", id, own);
            if (!own.isEmpty()) {
                issues.addAll(own);
                continue;
            }
            externals.add(new ExternalRow(UUID.fromString(id), FinanceEntitlement.PROVIDER, id, grantedAtMicros));
            countLoss(losses, Loss.EXTERNAL_COLUMNS, true);
        }
        if (target.existingRows() instanceof ExistingRows.AllRows rows) {
            Set<UUID> restored = new HashSet<>();
            externals.stream().filter(FinanceEntitlement::isFinance).forEach(row -> restored.add(row.accountId()));
            for (ExternalRow row : rows.allFinanceRows()) {
                if (!restored.contains(row.accountId()) || !FinanceEntitlement.subjectMatches(row)) {
                    issues.add(Issue.of(Code.TARGET_ONLY_FINANCE_ROW, "external_identities", row.accountId().toString()));
                }
            }
        }
        externals.sort(Comparator.comparing((ExternalRow e) -> e.accountId().toString())
                .thenComparing(ExternalRow::provider)
                .thenComparing(ExternalRow::providerSubject));

        return new ReverseResult(target.markers(), new Snapshot(accounts, creds, externals), issues, kinds, losses,
                financeRevocations, targetOnly);
    }

    /** 회수 목록을 자격보다 먼저 적용한다(인증 계약 부록 M.2). 목록과 어긋나는 입력이면 전체를 멈춘다. */
    private static void checkRevocationList(List<MigratedItem> items, RevocationList revocationList, List<Issue> issues) {
        if (!(revocationList instanceof RevocationList.Confirmed list)) {
            issues.add(Issue.of(Code.REVOCATION_NOT_PRESERVED, "finance_revocations"));
            return;
        }
        Set<String> accounts = new HashSet<>();
        Set<String> granted = new HashSet<>();
        for (MigratedItem item : items) {
            switch (IdentityItemKind.of(item)) {
                case PROFILE, ACCOUNT_STATUS -> accounts.add(ownerIdOf(item));
                case FINANCE_ENTITLEMENT -> granted.add(ownerIdOf(item));
                default -> {
                    // 회수 목록과 비교할 항목이 아니다.
                }
            }
        }
        for (Revocation revocation : list.revocations()) {
            String id = revocation.accountId().toString();
            if (granted.contains(id)) {
                issues.add(Issue.of(Code.REVOCATION_NOT_PRESERVED, FinanceEntitlement.SK, id));
            } else if (!accounts.contains(id)) {
                issues.add(Issue.of(Code.ORPHAN_REFERENCE, "finance_revocations", id));
            }
        }
    }

    /** 회수된 자격을 목록으로 모은다. 상태를 알 수 없는 항목은 목록에 넣지 않지만 종류가 멈춤이라 전체가 실패한다. */
    private static List<Revocation> financeRevocations(List<MigratedItem> items, List<Issue> issues) {
        List<Revocation> out = new ArrayList<>();
        for (MigratedItem item : items) {
            if (IdentityItemKind.of(item) != IdentityItemKind.FINANCE_ENTITLEMENT_NOT_GRANTED
                    || !(FinanceEntitlement.REVOKED.equals(item.attribute("state")) || item.has("revokedAt"))) {
                continue;
            }
            String id = ownerIdOf(item);
            if (id == null) {
                issues.add(Issue.of(Code.INVALID_VALUE, FinanceEntitlement.SK));
            } else {
                out.add(new Revocation(UUID.fromString(id), item.attribute("revokedAt") instanceof Long at ? at : null));
            }
        }
        out.sort(Comparator.comparing(r -> r.accountId().toString()));
        return out;
    }

    /** 멈추는 종류의 보고. 여기에 따로 적지 않은 종류도 이름으로 보고하고 멈춘다. */
    private static Issue stopIssue(IdentityItemKind kind) {
        return switch (kind) {
            case UNKNOWN -> Issue.of(Code.COUNT_MISMATCH, "unexpected_item");
            case REVOKE_PENDING_OPEN -> Issue.of(Code.REVOKE_NOT_FINISHED, "REVOKE_PENDING#");
            case FINANCE_ENTITLEMENT_NOT_GRANTED -> Issue.of(Code.REVOCATION_NOT_PRESERVED, FinanceEntitlement.SK);
            default -> Issue.of(Code.COUNT_MISMATCH, kind.name());
        };
    }

    /** 입력에 항목이 하나도 없는 기존 계정 수. */
    private static int countTargetOnly(List<MigratedItem> items, Set<UUID> existingAccounts) {
        Set<String> source = new HashSet<>();
        for (MigratedItem item : items) {
            switch (IdentityItemKind.of(item)) {
                case PROFILE, ACCOUNT_STATUS, PASSWORD_CREDENTIAL -> source.add(ownerIdOf(item));
                default -> {
                    // 계정이 있다는 근거가 아니다.
                }
            }
        }
        return (int) existingAccounts.stream().filter(id -> !source.contains(id.toString())).count();
    }

    /**
     * 이미 있는 행을 되돌릴 재발급 번호로 맞출 수 있는지 본다(V3 트리거 규칙).
     * 비밀번호가 같으면 번호를 유지하거나 올릴 수 있다. 비밀번호가 다르면 비밀번호를 먼저 바꾸는 순간 "기존 + 1"이 되므로
     * 그보다 작은 번호로는 맞출 수 없다. 더 큰 번호는 비밀번호와 번호를 두 번의 UPDATE로 나눠야 맞는다.
     */
    private static boolean revisionReachable(CredentialRow existing, String passwordHash, long revision) {
        if (existing == null) {
            return true;
        }
        long lowest = existing.passwordHash().equals(passwordHash)
                ? existing.credentialRevision() : existing.credentialRevision() + 1;
        return revision >= lowest;
    }

    /**
     * 회수 기준 시각(revokedAfter·mcpRevokedAfter)은 Aurora에 열이 없다. 회수 뒤 다시 부여하거나 정지를 푼 계정은
     * "허용 + 예전 마커"가 정상 상태이므로, 되돌린 뒤에도 마커를 지킨다고 확인됐으면 되돌린다.
     * 확인되지 않았으면 접근을 허용하는 상태의 계정은 실패로 보고한다. 값의 형식은 방식과 상관없이 본다.
     */
    private static void checkRevocation(MigratedItem status, String accountStatus, String devAiAccess,
                                        RevocationMarkers markers, String id, List<Issue> own) {
        boolean kept = switch (markers) {
            case EXISTING_TABLE_PRESERVED, NEW_TABLE_MARKERS_RAISED -> true;
            case NOT_CONFIRMED -> false;
        };
        boolean active = "ACTIVE".equals(accountStatus);
        if (status.has("revokedAfter") && longAttr(status, "revokedAfter", id, own) != null && active && !kept) {
            own.add(Issue.of(Code.REVOCATION_NOT_PRESERVED, "revokedAfter", id));
        }
        if (status.has("mcpRevokedAfter") && longAttr(status, "mcpRevokedAfter", id, own) != null
                && active && "GRANTED".equals(devAiAccess) && !kept) {
            own.add(Issue.of(Code.REVOCATION_NOT_PRESERVED, "mcpRevokedAfter", id));
        }
    }

    /** 대상 스키마에 열이나 허용 값이 없으면 실패로 보고한다. 값을 바꾸거나 빼고 되돌리지 않는다. */
    private static void checkTargetSchema(int schema, String accountStatus, Long version, String devAiAccess,
                                          Long credentialRevision, String id, List<Issue> own) {
        if (schema < CREDENTIAL_REVISION_SINCE && credentialRevision != null && credentialRevision != 0) {
            own.add(Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "credentialRevision", id));
        }
        if (schema < ACCOUNT_LIFECYCLE_SINCE && "SUSPENDED".equals(accountStatus)) {
            own.add(Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "accountStatus", id));
        }
        if (schema < ACCOUNT_LIFECYCLE_SINCE && version != null && version != 0) {
            own.add(Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "version", id));
        }
        if (schema < DEV_AI_ACCESS_SINCE && devAiAccess != null) {
            own.add(Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "devAiAccess", id));
        }
    }

    /** 아는 속성만 있고 schemaVersion이 아는 값인지 본다. 아니면 종류 이름만 보고한다. */
    private static boolean knownShape(MigratedItem item, IdentityItemKind kind, String owner, List<Issue> issues) {
        List<String> ids = owner == null ? List.of() : List.of(owner);
        boolean known = true;
        if (!KNOWN_ATTRIBUTES.get(kind).containsAll(item.attributes().keySet())) {
            issues.add(new Issue(Code.UNKNOWN_ATTRIBUTE, ids, kind.name()));
            known = false;
        }
        Object schemaVersion = item.attribute("schemaVersion");
        if (schemaVersion != null && !schemaVersion.equals(IdentityItemConverter.SCHEMA_VERSION)) {
            issues.add(new Issue(Code.INVALID_VALUE, ids, "schemaVersion"));
            known = false;
        }
        return known;
    }

    private static void putByAccount(Map<String, MigratedItem> target, MigratedItem item, List<Issue> issues) {
        String id = ownerIdOf(item);
        if (id == null) {
            issues.add(Issue.of(Code.INVALID_VALUE, "accountId"));
        } else {
            target.putIfAbsent(id, item);
        }
    }

    private static void requireKnownOwner(MigratedItem item, String kind, Set<String> knownIds, List<Issue> issues) {
        String id = ownerIdOf(item);
        if (id == null) {
            issues.add(Issue.of(Code.INVALID_VALUE, kind));
        } else if (!knownIds.contains(id)) {
            issues.add(Issue.of(Code.ORPHAN_REFERENCE, kind, id));
        }
    }

    private static void countLoss(Map<Loss, Integer> losses, Loss loss, boolean lost) {
        if (lost) {
            losses.merge(loss, 1, Integer::sum);
        }
    }

    private static String enumAttr(MigratedItem item, String attr, Set<String> allowed, String id, List<Issue> own) {
        String value = stringAttr(item, attr, id, own);
        if (value != null && !allowed.contains(value)) {
            own.add(Issue.of(Code.UNKNOWN_ENUM, attr, id));
        }
        return value;
    }

    private static Long nonNegativeAttr(MigratedItem item, String attr, String id, List<Issue> own) {
        Long value = longAttr(item, attr, id, own);
        if (value != null && value < 0) {
            own.add(Issue.of(Code.INVALID_VALUE, attr, id));
        }
        return value;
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

    /** 항목의 계정 UUID. UUID 형식이 아니면 null이다(보고에는 종류 접두만 쓴다). */
    private static String ownerIdOf(MigratedItem item) {
        String candidate = null;
        if (item.table() == Table.ACCOUNT_STATUS) {
            candidate = item.pk();
        } else if (accountKeyed(item)) {
            candidate = item.pk().substring(item.pk().indexOf('#') + 1);
        } else if (item.attribute("accountId") instanceof String accountId) {
            candidate = accountId;
        }
        return candidate != null && UUID_FORMAT.matcher(candidate).matches() ? candidate : null;
    }

    private static boolean accountKeyed(MigratedItem item) {
        return ACCOUNT_KEYED.stream().anyMatch(item.pk()::startsWith);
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
