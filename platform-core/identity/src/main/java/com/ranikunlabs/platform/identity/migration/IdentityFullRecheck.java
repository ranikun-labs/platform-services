package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.VerificationReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TargetReader;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.UUID;

/**
 * 전환 직전 전체 재비교(RPL-601). 체크포인트를 읽지 않고 원천을 처음부터 끝까지 읽어, 원천이 만들 항목과 대상 현재 값을 맞춰 본다.
 *
 * <p>읽기 전용이다. 생성자가 받는 대상은 {@link TargetReader}뿐이므로 쓰기·삭제 호출이 타입 수준에서 불가능하다.
 * 변환·검증은 {@link IdentityItemConverter}, {@link IdentityMigrationVerifier}를 그대로 쓴다.
 *
 * <p>보고는 종류별 개수만 담는다. 계정 UUID·이메일·해시·외부 subject·속성 값은 보고하지 않는다.
 * 라벨은 테이블과 키 접두(예: {@code IDENTITY/ACCT#/PROFILE})만 쓴다.
 *
 * <p>대상에만 있는 계정(원천에 없는 계정)은 {@link TargetReader#listAccountIds()}로 전부 열거해 {@code TARGET_ONLY_ACCOUNT}로 센다.
 * 열거가 끊기면 예외이고 보고서를 내지 않는다(일치로 답하지 않는다). 실행 표식({@code xferRunId} 등)은 원천 내용이 아니므로 내용 비교에서 뺀다.
 * 재비교는 쓰기를 멈춘 상태에서만 판정한다. 상태·ACCT# 항목이 없는 고아 항목(예: 계정 없는 잠금 항목)은 찾지 못한다.
 * 그래서 {@link RecheckReport#complete()}가 참이어도 고아 항목이 없다는 증명이 아니다.
 * 원천 총수는 개수만 비교한다. 실행 시작과 끝의 총수 비교는 개수 변화만 잡는다.
 */
public final class IdentityFullRecheck {

    /** 표식이 붙은 대상 전용 계정의 요약값. 저장된 목록에는 들어갈 수 없고, 재비교에서는 항상 실패다(계약 3.18). */
    public static final String RUN_MARKED_DIGEST = "RUN_MARKED";

    private final IdentityItemConverter converter;
    private final IdentityMigrationVerifier verifier;
    private final Source source;
    private final TargetReader target;

    public IdentityFullRecheck(EmailIndexKeyer emailKeyer, Source source, TargetReader target) {
        this(emailKeyer, source, target, IdentityFinanceEntitlement.UNKNOWN_SOURCE);
    }

    /** 회수 목록을 주입하는 재비교. 이관 실행에 쓴 입력과 같은 입력을 넣어야 거짓 실패가 나지 않는다. */
    public IdentityFullRecheck(EmailIndexKeyer emailKeyer, Source source, TargetReader target,
                               IdentityFinanceEntitlement.RevocationSource revocations) {
        IdentityFinanceEntitlement.RevocationSource once = IdentityFinanceEntitlement.once(
                Objects.requireNonNull(revocations, "revocations"));
        this.converter = new IdentityItemConverter(Objects.requireNonNull(emailKeyer, "emailKeyer"), once);
        this.verifier = new IdentityMigrationVerifier(emailKeyer, once);
        this.source = Objects.requireNonNull(source, "source");
        this.target = Objects.requireNonNull(target, "target");
    }

    /** 원천을 처음부터 끝까지 읽어 재비교한다. 체크포인트를 읽지도 쓰지도 않는다. 대상 전용 계정은 모두 실패로 센다. */
    public RecheckReport run(int pageSize) {
        return runWith(pageSize, null, null, false);
    }

    /**
     * 대상 전용 계정을 저장된 목록과 대조해 재비교한다(계약 3.18). 목록은 계정 번호와 요약값뿐이다.
     * {@code expectedTargetOnly}가 null이면 목록이 없거나 깨졌거나 다른 대상의 것이다. 그러면 실패로 센다.
     * 요약값은 {@code digester}가 계정 묶음마다 만든다. 목록에 있고 요약값이 같은 계정만 정상이다.
     */
    public RecheckReport run(int pageSize, Map<String, String> expectedTargetOnly,
                             Function<List<MigratedItem>, String> digester) {
        Objects.requireNonNull(digester, "digester");
        return runWith(pageSize, expectedTargetOnly, digester, true);
    }

    private RecheckReport runWith(int pageSize, Map<String, String> expectedTargetOnly,
                                  Function<List<MigratedItem>, String> digester, boolean requireList) {
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive");
        }
        Optional<SourceTotals> declaredStart = IdentityTransferRunner.guarded("원천 총수 읽기", source::declaredTotals);
        Map<String, Long> findings = new TreeMap<>();
        long accounts = 0L;
        long credentials = 0L;
        long externals = 0L;
        String cursor = "";
        Set<String> sourceIds = new HashSet<>();
        // 대상 묶음은 테이블을 한 번만 읽어 만든다(읽기 전용).
        Map<String, List<MigratedItem>> targetGroups = IdentityTransferRunner.guarded("대상 조회", target::scanAccountGroups);
        while (true) {
            String from = cursor;
            Snapshot page = IdentityTransferRunner.guarded("원천 읽기", () -> source.readPage(from, pageSize));
            IdentityTransferRunner.validatePage(page, pageSize);
            if (page.accounts().isEmpty()) {
                break;
            }
            for (AccountRow account : page.accounts()) {
                String id = account.id().toString();
                if (id.compareTo(cursor) <= 0) {
                    throw new TransferException("원천 정렬 위반: 계정 순서가 커서보다 뒤가 아니다");
                }
                cursor = id;
                sourceIds.add(id);
                accounts++;
                List<CredentialRow> ownCredentials = IdentityTransferRunner.credentialsOf(page, account.id());
                List<ExternalRow> ownExternals = IdentityTransferRunner.externalsOf(page, account.id());
                credentials += ownCredentials.size();
                externals += ownExternals.size();
                compareAccount(account, ownCredentials, ownExternals, findings, targetGroups);
            }
        }
        // 대상 열거가 끊기면 여기서 예외다. 일부만 본 결과를 일치로 내지 않는다.
        Set<String> targetIds = IdentityTransferRunner.guarded("대상 계정 열거", target::listAccountIds);
        if (requireList && expectedTargetOnly == null) {
            increment(findings, "TARGET_ONLY_LIST_MISSING");
        }
        // 목록에 있고 지금도 대상 전용인 계정(같은 요약값이든 바뀌었든)은 여기서 한 번만 센다.
        Set<String> seenTargetOnly = new HashSet<>();
        for (String id : targetIds) {
            if (sourceIds.contains(id)) {
                continue;
            }
            String now = digester == null ? null : digester.apply(targetGroups.getOrDefault(id, List.of()));
            seenTargetOnly.add(id);
            // 표식이 붙은 대상 전용 계정은 목록에 같은 값이 있어도 항상 실패다(계약 3.18).
            if (RUN_MARKED_DIGEST.equals(now)) {
                increment(findings, "TARGET_ONLY_RUN_MARKED");
                continue;
            }
            String known = expectedTargetOnly == null ? null : expectedTargetOnly.get(id);
            if (known == null) {
                increment(findings, "TARGET_ONLY_ACCOUNT");
                continue;
            }
            if (!known.equals(now)) {
                increment(findings, "TARGET_ONLY_CHANGED");
            }
        }
        if (expectedTargetOnly != null) {
            for (String id : expectedTargetOnly.keySet()) {
                if (!seenTargetOnly.contains(id)) {
                    increment(findings, "TARGET_ONLY_MISSING");
                }
            }
        }
        Optional<SourceTotals> declaredEnd = IdentityTransferRunner.guarded("원천 총수 읽기", source::declaredTotals);
        return new RecheckReport(declaredStart, declaredEnd, accounts, credentials, externals, findings);
    }

    private void compareAccount(AccountRow account, List<CredentialRow> ownCredentials, List<ExternalRow> ownExternals,
                                Map<String, Long> findings, Map<String, List<MigratedItem>> targetGroups) {
        UUID id = account.id();
        Snapshot single = new Snapshot(List.of(account), ownCredentials, ownExternals);
        ConversionResult conversion = converter.convert(single);
        List<MigratedItem> planned = List.of();
        boolean accepted = conversion.issues().isEmpty() && conversion.acceptedAccountIds().contains(id);
        if (accepted) {
            VerificationReport verification = verifier.verify(single, conversion);
            if (verification.passed()) {
                planned = conversion.items();
            } else {
                for (Issue issue : verification.violations()) {
                    increment(findings, "VERIFY." + issue.code().name());
                }
            }
        } else {
            for (Issue issue : conversion.issues()) {
                increment(findings, "REJECTED." + issue.code().name());
            }
        }

        List<MigratedItem> owned = targetGroups.getOrDefault(id.toString(), List.of());
        // 사본 행 계정의 상태 행은 세 값만 비교한다. 회수 시각과 갱신 시각은 이관이 만든 것이 아니다(RPL-565 G-9).
        boolean copyOrigin = owned.stream().anyMatch(i -> i.table() == Table.IDENTITY && "PROFILE".equals(i.sk())
                && IdentityTransferRunner.ORIGIN_COPY.equals(i.attribute(IdentityTransferRunner.ORIGIN_ATTR)));
        Set<String> plannedKeys = new HashSet<>();
        for (MigratedItem item : planned) {
            plannedKeys.add(keyOf(item));
            Optional<MigratedItem> current = IdentityTransferRunner.guarded("대상 읽기",
                    () -> target.get(item.table(), item.pk(), item.sk()));
            if (current.isEmpty()) {
                increment(findings, "MISSING." + labelOf(item));
            } else if (copyOrigin && item.table() == Table.ACCOUNT_STATUS) {
                if (!IdentityTransferRunner.copyCheckOf(current.get()).equals(IdentityTransferRunner.copyCheckOf(item))) {
                    increment(findings, "DIFFERS." + labelOf(item));
                }
            } else if (!IdentityTransferRunner.withoutRunMarker(current.get()).equals(item)) {
                increment(findings, "DIFFERS." + labelOf(item));
            }
        }
        for (MigratedItem item : owned) {
            if (!plannedKeys.contains(keyOf(item))) {
                increment(findings, "TARGET_ONLY." + labelOf(item));
            }
        }
    }

    /** 종류 라벨: 테이블/pk 접두/sk 접두. 값(UUID·HMAC·subject·이메일)은 넣지 않는다. */
    static String labelOf(MigratedItem item) {
        String pk = item.pk() == null ? "" : item.pk();
        String pkKind = pk.indexOf('#') < 0 ? "ID" : pk.substring(0, pk.indexOf('#') + 1);
        String sk = item.sk() == null ? "-" : item.sk();
        String skKind = sk.indexOf('#') < 0 ? sk : sk.substring(0, sk.indexOf('#') + 1);
        return item.table().name() + "/" + pkKind + "/" + skKind;
    }

    private static String keyOf(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
    }

    private static void increment(Map<String, Long> findings, String label) {
        findings.merge(label, 1L, Long::sum);
    }

    /**
     * 재비교 보고서. {@code findings}는 "MISSING.&lt;라벨&gt;", "DIFFERS.&lt;라벨&gt;", "TARGET_ONLY.&lt;라벨&gt;",
     * "REJECTED.&lt;코드&gt;", "VERIFY.&lt;코드&gt;"별 개수다. 값은 담지 않는다.
     */
    public record RecheckReport(Optional<SourceTotals> declaredStart, Optional<SourceTotals> declaredEnd,
                                long accountsRead, long credentialsRead, long externalsRead,
                                Map<String, Long> findings) {

        public RecheckReport {
            Objects.requireNonNull(declaredStart, "declaredStart");
            Objects.requireNonNull(declaredEnd, "declaredEnd");
            findings = Map.copyOf(findings);
        }

        /**
         * 일치 판정. 참이려면 총수를 알고, 시작과 끝의 총수가 같고, 읽은 개수가 총수와 같고, 발견 사항이 없어야 한다.
         */
        public boolean complete() {
            if (declaredStart.isEmpty() || !declaredStart.equals(declaredEnd)) {
                return false;
            }
            SourceTotals total = declaredStart.get();
            return total.accounts() > 0L
                    && accountsRead == total.accounts()
                    && credentialsRead == total.credentials()
                    && externalsRead == total.externals()
                    && findings.isEmpty();
        }

        /** 발견 사항 종류 개수 목록(라벨 순). 값은 없다. */
        public List<String> findingLines() {
            List<String> lines = new ArrayList<>();
            new TreeMap<>(findings).forEach((k, v) -> lines.add(k + "=" + v));
            return lines;
        }
    }
}
