package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 원천 읽기 스냅샷과 대상에서 역변환한 스냅샷을 계정 단위로 센다(계약 3.15, M5). 읽기 전용이다.
 *
 * <p>회원 값·이메일·해시·계정 번호는 결과에 담지 않는다. 건수만 돌려준다.
 * 갱신 시각 차이는 일반 값 차이에 섞지 않고 따로 센다(사본 행 G-9 구분). 이 차이를 일치로 볼지는 설계가 정하지 않았으므로
 * 여기서는 일치로 보지 않는다.
 */
public final class ReverseComparison {

    private ReverseComparison() {
    }

    /** 비교 결과 건수. {@link #fieldDiffs}의 키는 사람이 읽는 항목 이름이다. */
    public record Counts(int sourceAccounts, int targetAccounts, int missing, int extra,
                         Map<String, Integer> fieldDiffs, int copyUpdatedAtDiffs, int credentialDiffs, int externalDiffs,
                         int revokedFinanceOmitted) {
        public Counts {
            fieldDiffs = Map.copyOf(fieldDiffs);
        }

        public int fieldDiffTotal() {
            return fieldDiffs.values().stream().mapToInt(Integer::intValue).sum();
        }

        /**
         * 빠진 행·남는 행·값·자격 증명·외부 계정·갱신 시각 차이와 회수로 빠진 Finance 자격이 모두 0이면 참이다.
         * 회수로 빠진 자격은 일치로도 데이터 누락으로도 세지 않는다. 엄격한 쪽으로 불일치 취급한다(계약 §3.19).
         */
        public boolean clean() {
            return missing == 0 && extra == 0 && fieldDiffTotal() == 0 && copyUpdatedAtDiffs == 0
                    && credentialDiffs == 0 && externalDiffs == 0 && revokedFinanceOmitted == 0;
        }
    }

    /**
     * @param copyAccounts 사본 행 계정(대상 PROFILE의 출처 표식이 COPY인 계정). 이 계정의 갱신 시각 차이는 따로 센다.
     *                     그 밖의 계정의 갱신 시각 차이는 일반 값 차이("갱신 시각")로 센다.
     */
    public static Counts compare(Snapshot source, Snapshot target, Set<UUID> copyAccounts) {
        return compare(source, target, copyAccounts, Set.of());
    }

    /**
     * @param revokedFinance 역변환이 회수된 Finance 자격으로 보고한 계정. 이 계정의 원천 Finance 행은 대상에 없는 것이 정상이므로
     *                       "회수로 빠짐"으로 따로 센다.
     */
    public static Counts compare(Snapshot source, Snapshot target, Set<UUID> copyAccounts, Set<UUID> revokedFinance) {
        int revokedOmitted = 0;
        List<ExternalRow> sourceExternals = new ArrayList<>();
        for (ExternalRow row : source.externals()) {
            if (IdentityFinanceEntitlement.PROVIDER.equals(row.provider()) && revokedFinance.contains(row.accountId())) {
                revokedOmitted++;
            } else {
                sourceExternals.add(row);
            }
        }
        Map<UUID, AccountRow> src = new HashMap<>();
        for (AccountRow a : source.accounts()) {
            src.put(a.id(), a);
        }
        Map<UUID, AccountRow> tgt = new HashMap<>();
        for (AccountRow a : target.accounts()) {
            tgt.put(a.id(), a);
        }
        int missing = 0;
        int extra = 0;
        Map<String, Integer> fields = new LinkedHashMap<>();
        for (String name : List.of("상태", "이메일", "생성 시각", "버전", "개발 AI 접근", "갱신 시각")) {
            fields.put(name, 0);
        }
        int copyUpdated = 0;
        for (Map.Entry<UUID, AccountRow> e : src.entrySet()) {
            AccountRow s = e.getValue();
            AccountRow t = tgt.get(e.getKey());
            if (t == null) {
                missing++;
                continue;
            }
            bump(fields, "상태", !Objects.equals(s.status(), t.status()));
            bump(fields, "이메일", !Objects.equals(normalize(s.primaryEmail()), normalize(t.primaryEmail())));
            bump(fields, "생성 시각", s.createdAtMicros() != t.createdAtMicros());
            bump(fields, "버전", s.version() != t.version());
            bump(fields, "개발 AI 접근", !Objects.equals(s.devAiAccess(), t.devAiAccess()));
            if (s.updatedAtMicros() != t.updatedAtMicros()) {
                if (copyAccounts.contains(e.getKey())) {
                    copyUpdated++;
                } else {
                    bump(fields, "갱신 시각", true);
                }
            }
        }
        for (UUID id : tgt.keySet()) {
            if (!src.containsKey(id)) {
                extra++;
            }
        }
        int credentialDiffs = credentialDiffs(source.credentials(), target.credentials());
        int externalDiffs = externalDiffs(sourceExternals, target.externals());
        return new Counts(src.size(), tgt.size(), missing, extra, fields, copyUpdated, credentialDiffs, externalDiffs,
                revokedOmitted);
    }

    private static void bump(Map<String, Integer> fields, String name, boolean differs) {
        if (differs) {
            fields.merge(name, 1, Integer::sum);
        }
    }

    private static String normalize(String email) {
        if (email == null) {
            return null;
        }
        return DevAiEmail.normalize(email).orElse(email);
    }

    /** 자격 증명: 계정별로 로그인 ID·해시·개정 번호를 본다. 있는 쪽과 없는 쪽이 다르면 차이다. */
    private static int credentialDiffs(List<CredentialRow> source, List<CredentialRow> target) {
        Map<UUID, CredentialRow> src = new HashMap<>();
        for (CredentialRow c : source) {
            src.put(c.accountId(), c);
        }
        Map<UUID, CredentialRow> tgt = new HashMap<>();
        for (CredentialRow c : target) {
            tgt.put(c.accountId(), c);
        }
        Set<UUID> all = new HashSet<>(src.keySet());
        all.addAll(tgt.keySet());
        int diffs = 0;
        for (UUID id : all) {
            CredentialRow s = src.get(id);
            CredentialRow t = tgt.get(id);
            if (s == null || t == null || !Objects.equals(s.loginId(), t.loginId())
                    || !Objects.equals(s.passwordHash(), t.passwordHash()) || s.credentialRevision() != t.credentialRevision()) {
                diffs++;
            }
        }
        return diffs;
    }

    /** 외부 계정: 계정별 행 집합을 비교한다. 외부 식별자는 세기만 하고 출력하지 않는다. */
    private static int externalDiffs(List<ExternalRow> source, List<ExternalRow> target) {
        Map<UUID, Set<String>> src = groupExternals(source);
        Map<UUID, Set<String>> tgt = groupExternals(target);
        Set<UUID> all = new HashSet<>(src.keySet());
        all.addAll(tgt.keySet());
        int diffs = 0;
        for (UUID id : all) {
            if (!Objects.equals(src.getOrDefault(id, Set.of()), tgt.getOrDefault(id, Set.of()))) {
                diffs++;
            }
        }
        return diffs;
    }

    private static Map<UUID, Set<String>> groupExternals(List<ExternalRow> rows) {
        Map<UUID, Set<String>> out = new HashMap<>();
        for (ExternalRow r : rows) {
            out.computeIfAbsent(r.accountId(), k -> new HashSet<>())
                    .add(r.provider() + "\u0000" + r.providerSubject() + "\u0000" + r.createdAtMicros());
        }
        return out;
    }
}
