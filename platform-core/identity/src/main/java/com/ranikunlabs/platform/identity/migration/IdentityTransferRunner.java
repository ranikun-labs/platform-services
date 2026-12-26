package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.VerificationReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Checkpoint;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.CheckpointStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL Identity → DynamoDB 이관 실행기(RPL-601). 변환·검증은 기존 {@link IdentityItemConverter},
 * {@link IdentityMigrationVerifier}를 그대로 쓰고, 여기서는 읽기·비교·쓰기·체크포인트·되돌리기 순서만 맡는다.
 *
 * <p>규칙:
 * <ul>
 *   <li>기본은 dry-run이다. dry-run은 대상 쓰기·삭제를 호출하지 않고 체크포인트도 저장하지 않는다.</li>
 *   <li>계정 하나의 항목 묶음은 전부 쓰거나 하나도 쓰지 않는다({@link Target#writeAllIfAbsent}).</li>
 *   <li>대상에 항목이 있으면 어떤 속성도 쓰지 않는다. 같으면 "이미 적재됨", 다르면 "불일치"다.</li>
 *   <li>원천이 회수 상태인 계정은 회수 정보(revokedAfter, mcpRevokedAfter, REVOKE_PENDING#)를 모두 만들 수 있을 때만
 *       쓴다. 현재 변환기는 그 정보를 만들지 않으므로 새로 쓰지 않고 거절한다(추측 금지).</li>
 *   <li>원천에만 회수가 있고 대상이 회수 상태가 아니면 "전환 차단"이다. 다른 불일치보다 우선한다.</li>
 *   <li>보고서·체크포인트·예외에는 계정 UUID, 종류, 개수, 검증 코드 이름만 담는다.</li>
 * </ul>
 */
public final class IdentityTransferRunner {

    public static final int DEFAULT_PAGE_SIZE = 100;
    /** 실행을 멈추는 검증 코드. 계정을 격리하는 것으로는 안전하지 않다고 보는 코드다(제안, 매핑 명세 2.6). */
    private static final Set<Code> ABORT_CODES =
            Set.of(Code.EMAIL_KEY_MISMATCH, Code.LOCK_HAS_VERIFIED_OR_PENDING, Code.COUNT_MISMATCH);
    private static final String REVOKED = "REVOKED";
    private static final String REVOKE_PENDING = "REVOKE_PENDING#";
    private static final String REASON_REVOCATION_UNMAPPED = "REVOCATION_UNMAPPED";
    private static final String REASON_PLANNED_DUPLICATE = "PLANNED_DUPLICATE_KEY";
    private static final String REASON_SOURCE_ONLY_REVOKED = "SOURCE_ONLY_REVOKED";

    /** 계정 하나의 결과. */
    public enum Outcome {
        /** 쓰기 모드에서 새로 썼다. */
        WRITTEN,
        /** dry-run에서 쓸 대상으로 판정했다. */
        WOULD_WRITE,
        /** 대상에 같은 항목이 이미 있다. */
        ALREADY_LOADED,
        /** 대상에 항목이 있으나 값이 다르다. 사람이 판단한다. */
        MISMATCH,
        /** 원천에만 회수가 있다. 회수 상태가 아닌 대상을 회수로 바꾸지 않는다. */
        BLOCKED,
        /** 변환·검증 또는 회수 정보 부족으로 쓰지 않았다. */
        REJECTED
    }

    public record Options(boolean writeEnabled, String toolVersion, int pageSize) {
        public Options {
            Objects.requireNonNull(toolVersion, "toolVersion");
            if (pageSize <= 0) {
                throw new IllegalArgumentException("pageSize must be positive");
            }
        }

        public static Options dryRun(String toolVersion) {
            return new Options(false, toolVersion, DEFAULT_PAGE_SIZE);
        }

        public static Options write(String toolVersion) {
            return new Options(true, toolVersion, DEFAULT_PAGE_SIZE);
        }
    }

    /** 계정 UUID와 결과·사유 이름만 담는다. 값은 담지 않는다. */
    public record AccountResult(UUID accountId, Outcome outcome, List<String> reasons) {
        public AccountResult {
            reasons = List.copyOf(reasons);
        }
    }

    public record Report(boolean dryRun, boolean resumed, long processed, List<AccountResult> results) {
        public Report {
            results = List.copyOf(results);
        }

        public long count(Outcome outcome) {
            return results.stream().filter(r -> r.outcome() == outcome).count();
        }
    }

    /** 실행 결과. {@code createdItems}는 이 실행이 실제로 쓴 항목만 담는다(메모리 안에서만 쓴다, 영속 원장은 없다). */
    public record RunResult(Report report, List<MigratedItem> createdItems) {
        public RunResult {
            createdItems = List.copyOf(createdItems);
        }
    }

    /** 되돌리기 결과. 지운 수, 이미 없음, 런타임 변경, 회수 표식으로 나눠 보고한다. */
    public record RollbackReport(boolean applied, int targeted, int alreadyGone, int skippedRuntimeChanged,
                                 int skippedRevocationMarked) {
    }

    private final IdentityItemConverter converter;
    private final IdentityMigrationVerifier verifier;
    private final Source source;
    private final Target target;
    private final CheckpointStore checkpoints;

    public IdentityTransferRunner(EmailIndexKeyer emailKeyer, Source source, Target target,
                                  CheckpointStore checkpoints) {
        this.converter = new IdentityItemConverter(Objects.requireNonNull(emailKeyer, "emailKeyer"));
        this.verifier = new IdentityMigrationVerifier(emailKeyer);
        this.source = Objects.requireNonNull(source, "source");
        this.target = Objects.requireNonNull(target, "target");
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
    }

    public RunResult run(Options options) {
        Objects.requireNonNull(options, "options");
        Optional<Checkpoint> saved = checkpoints.load();
        String cursor = "";
        long processed = 0L;
        if (saved.isPresent()) {
            Checkpoint checkpoint = saved.get();
            if (!options.toolVersion().equals(checkpoint.toolVersion())) {
                throw new TransferException("체크포인트 도구 버전이 달라 재개를 거절한다");
            }
            cursor = checkpoint.lastAccountId();
            processed = checkpoint.processed();
        }

        List<AccountResult> results = new ArrayList<>();
        List<MigratedItem> created = new ArrayList<>();
        Set<String> plannedKeys = new HashSet<>();
        while (true) {
            Snapshot page = source.readPage(cursor, options.pageSize());
            if (page.accounts().isEmpty()) {
                break;
            }
            for (AccountRow account : page.accounts()) {
                String id = account.id().toString();
                if (id.compareTo(cursor) <= 0) {
                    throw new TransferException("원천 정렬 위반: 계정 순서가 커서보다 뒤가 아니다");
                }
                results.add(processAccount(account, page, options, plannedKeys, created));
                processed++;
                cursor = id;
                if (options.writeEnabled()) {
                    saveCheckpoint(new Checkpoint(cursor, processed, options.toolVersion()));
                }
            }
        }
        return new RunResult(new Report(!options.writeEnabled(), saved.isPresent(), processed, results), created);
    }

    /**
     * 이 실행이 만든 항목만 되돌린다. 값이 이관 값과 같고 회수 표식이 없을 때만 지운다.
     * {@code apply}가 false면 지우지 않고 대상 수만 센다.
     */
    public RollbackReport rollback(List<MigratedItem> created, boolean apply) {
        Objects.requireNonNull(created, "created");
        int targeted = 0;
        int gone = 0;
        int runtime = 0;
        int revocation = 0;
        for (MigratedItem expected : created) {
            Optional<MigratedItem> current = target.get(expected.table(), expected.pk(), expected.sk());
            if (current.isEmpty()) {
                gone++;
            } else if (isRevocationMarked(current.get())) {
                revocation++;
            } else if (!current.get().equals(expected)) {
                runtime++;
            } else if (!apply) {
                targeted++;
            } else if (target.deleteIfEquals(expected)) {
                targeted++;
            } else {
                runtime++;
            }
        }
        return new RollbackReport(apply, targeted, gone, runtime, revocation);
    }

    private AccountResult processAccount(AccountRow account, Snapshot page, Options options,
                                         Set<String> plannedKeys, List<MigratedItem> created) {
        UUID id = account.id();
        Snapshot single = new Snapshot(List.of(account), credentialsOf(page, id), externalsOf(page, id));
        ConversionResult conversion = converter.convert(single);
        if (!conversion.issues().isEmpty()) {
            return rejected(id, conversion.issues().stream().map(i -> i.code().name()).toList());
        }
        VerificationReport verification = verifier.verify(single, conversion);
        if (!verification.passed()) {
            List<String> reasons = verification.violations().stream().map(i -> i.code().name()).distinct().toList();
            for (Code code : codesOf(verification)) {
                if (ABORT_CODES.contains(code)) {
                    throw new TransferException("실행 중단: 검증 코드 " + code.name() + ", 계정 " + id);
                }
            }
            return rejected(id, reasons);
        }

        List<MigratedItem> planned = conversion.items();
        List<String> keys = planned.stream().map(IdentityTransferRunner::keyOf).toList();
        List<Optional<MigratedItem>> current = planned.stream()
                .map(item -> target.get(item.table(), item.pk(), item.sk()))
                .toList();
        boolean sourceRevoked = REVOKED.equals(account.devAiAccess());
        long present = current.stream().filter(Optional::isPresent).count();

        if (present == 0) {
            if (sourceRevoked && !revocationComplete(planned)) {
                return rejected(id, List.of(REASON_REVOCATION_UNMAPPED));
            }
            if (new HashSet<>(keys).size() != keys.size() || keys.stream().anyMatch(plannedKeys::contains)) {
                return rejected(id, List.of(REASON_PLANNED_DUPLICATE));
            }
            if (!options.writeEnabled()) {
                plannedKeys.addAll(keys);
                return new AccountResult(id, Outcome.WOULD_WRITE, List.of());
            }
            try {
                target.writeAllIfAbsent(planned);
            } catch (RuntimeException e) {
                // 원인 예외 메시지에는 값이 섞일 수 있어 연결하지 않는다.
                throw new TransferException("쓰기 실패, 계정 " + id + "의 항목 묶음은 하나도 쓰이지 않았다");
            }
            plannedKeys.addAll(keys);
            created.addAll(planned);
            return new AccountResult(id, Outcome.WRITTEN, List.of());
        }

        if (sourceRevoked) {
            int statusIndex = indexOfStatus(planned);
            Optional<MigratedItem> status = statusIndex < 0 ? Optional.empty() : current.get(statusIndex);
            if (status.isEmpty() || !REVOKED.equals(status.get().attribute("devAiAccess"))) {
                return new AccountResult(id, Outcome.BLOCKED, List.of(REASON_SOURCE_ONLY_REVOKED));
            }
        }
        boolean allEqual = present == planned.size()
                && java.util.stream.IntStream.range(0, planned.size())
                .allMatch(i -> current.get(i).isPresent() && current.get(i).get().equals(planned.get(i)));
        return new AccountResult(id, allEqual ? Outcome.ALREADY_LOADED : Outcome.MISMATCH, List.of());
    }

    private void saveCheckpoint(Checkpoint checkpoint) {
        try {
            checkpoints.save(checkpoint);
        } catch (RuntimeException e) {
            throw new TransferException("체크포인트 저장 실패. 마지막으로 저장된 위치부터 재개한다");
        }
    }

    /** 회수 정보가 모두 있어야 회수 상태 항목을 쓴다. 현재 변환기는 이 정보를 만들지 않는다. */
    static boolean revocationComplete(List<MigratedItem> items) {
        boolean status = false;
        boolean pending = false;
        for (MigratedItem item : items) {
            if (item.table() == Table.ACCOUNT_STATUS && item.has("revokedAfter") && item.has("mcpRevokedAfter")) {
                status = true;
            }
            if (startsWith(item.pk(), REVOKE_PENDING) || startsWith(item.sk(), REVOKE_PENDING)) {
                pending = true;
            }
        }
        return status && pending;
    }

    static boolean isRevocationMarked(MigratedItem item) {
        return item.has("revokedAfter") || item.has("mcpRevokedAfter") || REVOKED.equals(item.attribute("devAiAccess"))
                || startsWith(item.pk(), REVOKE_PENDING) || startsWith(item.sk(), REVOKE_PENDING);
    }

    private static boolean startsWith(String value, String prefix) {
        return value != null && value.startsWith(prefix);
    }

    private static int indexOfStatus(List<MigratedItem> items) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).table() == Table.ACCOUNT_STATUS) {
                return i;
            }
        }
        return -1;
    }

    private static String keyOf(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
    }

    private static List<Code> codesOf(VerificationReport report) {
        return report.violations().stream().map(i -> i.code()).distinct().toList();
    }

    private static List<CredentialRow> credentialsOf(Snapshot page, UUID id) {
        return page.credentials().stream().filter(c -> c.accountId().equals(id)).toList();
    }

    private static List<ExternalRow> externalsOf(Snapshot page, UUID id) {
        return page.externals().stream().filter(e -> e.accountId().equals(id)).toList();
    }

    private static AccountResult rejected(UUID id, List<String> reasons) {
        return new AccountResult(id, Outcome.REJECTED, reasons);
    }
}
