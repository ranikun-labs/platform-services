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
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RefusalBeforeWrite;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RollbackRefusal;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RollbackCompletedUnlockFailed;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.WriteConditionFailed;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * PostgreSQL Identity → DynamoDB 이관 실행기(RPL-601). 변환·검증은 기존 {@link IdentityItemConverter},
 * {@link IdentityMigrationVerifier}를 그대로 쓰고, 여기서는 읽기·비교·쓰기·체크포인트·되돌리기 순서만 맡는다.
 *
 * <p>규칙:
 * <ul>
 *   <li>기본은 dry-run이다. dry-run은 체크포인트를 읽지 않고 처음부터 끝까지 읽으며, 대상 쓰기·삭제와 체크포인트 저장을 하지 않는다.</li>
 *   <li>계정 하나의 항목 묶음은 전부 쓰거나 하나도 쓰지 않는다({@link Target#writeAllIfAbsent}).</li>
 *   <li>대상에 항목이 있으면 어떤 속성도 쓰지 않는다. 같으면 "이미 적재됨", 다르면 "불일치"다.</li>
 *   <li>원천이 회수 상태인 계정은 대상 상태를 먼저 본다. 대상이 회수 상태가 아니면 "전환 차단"이고, 변환 이슈 코드는 사유에 함께 남긴다.</li>
 *   <li>원천 회수 계정은 회수 정보(revokedAfter, mcpRevokedAfter, REVOKE_PENDING#)를 모두 만들 수 있을 때만 쓴다.
 *       현재 변환기는 그 정보를 만들지 않으므로 새로 쓰지 않고 거절한다(추측 금지).</li>
 *   <li>실행 표식: 새로 쓴 계정의 상태 항목에 실행 id({@code xferRunId})와 쓴 버전({@code xferWrittenVersion})을 속성으로 넣는다.
 *       별도 항목을 만들지 않으므로 계정 삭제 도구가 모르는 행으로 보지 않고, 계정 삭제 때 함께 지워진다. 묶음 크기도 늘지 않는다.
 *       표식에는 계정 값(이메일·해시·subject·로그인 ID)을 담지 않는다. 표식은 되돌리기 판정과 원자적 쓰기에만 쓴다.
 *       계정 항목 묶음이 {@link #maxGroupItems}(기본 {@value #DEFAULT_MAX_GROUP_ITEMS})을 넘으면 그 계정은 쓰지 않고 {@code GROUP_TOO_LARGE}로 격리한다.</li>
 *   <li>되돌리기는 계정 단위다. 계정의 항목이 모두 이관 값과 같고(실행 표식 포함), 추가 항목과 회수 표식이 없을 때만 그 계정을 전부 지운다.
 *       조회와 삭제 사이에 바뀌면 조건부 삭제가 막고, 그 계정은 건너뛰어 결과에 드러낸다. 이미 지워진 계정은 {@code accountsAlreadyAbsent}로 센다.
 *       다른 실행의 표식이 붙은 계정은 표식이 맞지 않아 건너뛴다.</li>
 *   <li>보고서는 이번 실행의 결과와 체크포인트에 누적된 결과를 나눠 보여준다. 완료 뒤 재실행이 빈 결과로 성공처럼 보이지 않게 한다.</li>
 *   <li>완료는 {@link Report#complete()}만 판정한다(fail-closed). 원천 총수를 모르거나, 실행 도중 총수가 바뀌었거나,
 *       종류별 읽기 개수 또는 계정 처리 개수가 총수와 다르면 완료가 아니다.</li>
 *   <li>보고서·체크포인트에는 계정 UUID, 종류, 개수, 검증 코드 이름을 담는다. 예외 메시지에는 계정 UUID를 담지 않는다(고정 문구,
 *       검증 코드 이름, 예외 클래스 이름만).</li>
 * </ul>
 *
 * <p>한계(이번 범위에서 하지 않은 것):
 * <ul>
 *   <li>되돌리기 목록({@link RunResult#createdItems})은 메모리에만 있다. 목록을 잃으면 {@link #rollbackRun}이 상태 항목의
 *       실행 표식으로 계정을 다시 찾는다. 다만 원천 값으로 기대 묶음을 다시 만들므로, 이관 뒤 원천이 바뀐 계정은 건너뛴다.</li>
 *   <li>같은 이메일을 가진 두 계정 중 뒤의 계정만 불일치로 보고된다. 양쪽을 함께 보고하지 않는다.</li>
 *   <li>중단과 이어 하기 사이에 원천이 같은 수로 바뀌면 {@link Report#complete()}가 알아채지 못한다. 총수는 개수만 비교하고,
 *       이어 하기 실행은 앞 계정을 다시 읽지 않는다. 실제 연결 전에 원천 고정(스냅샷 시점 고정 또는 계정 단위 버전 확인)이 필요하다.</li>
 * </ul>
 */
public final class IdentityTransferRunner {

    public static final int DEFAULT_PAGE_SIZE = 100;
    /** 실행을 멈추는 검증 코드. 계정을 격리하는 것으로는 안전하지 않다고 보는 코드다(제안, 매핑 명세 2.6). */
    private static final Set<Code> ABORT_CODES =
            Set.of(Code.EMAIL_KEY_MISMATCH, Code.LOCK_HAS_VERIFIED_OR_PENDING, Code.COUNT_MISMATCH);
    private static final String REVOKED = "REVOKED";
    private static final String REVOKE_PENDING = "REVOKE_PENDING#";
    private static final String ACCT = "ACCT#";
    /** 실행 표식 속성 이름. 상태 항목에만 붙는다. 런타임은 이름으로 읽으므로 모르는 속성을 무시한다. */
    static final String RUN_ID_ATTR = "xferRunId";
    static final String RUN_VERSION_ATTR = "xferWrittenVersion";
    /** PROFILE에 붙이는 원천 상태 출처: 이관이 상태 행을 새로 만들었으면 CREATED, 사본 행을 그대로 두었으면 COPY (RPL-565 G-9). */
    static final String ORIGIN_ATTR = "xferStatusOrigin";
    static final String ORIGIN_CREATED = "CREATED";
    static final String ORIGIN_COPY = "COPY";
    /** 사본 행을 비교하는 세 값. 회수 시각(revokedAfter, mcpRevokedAfter)은 비교하지도 바꾸지도 않는다. */
    static final List<String> COPY_CHECK_ATTRS = List.of("version", "accountStatus", "devAiAccess");
    /** DynamoDB 한 트랜잭션의 최대 항목 수. 계정 묶음이 이보다 크면 그 계정은 쓰지 않는다. */
    public static final int DEFAULT_MAX_GROUP_ITEMS = 100;
    private static final String REASON_GROUP_TOO_LARGE = "GROUP_TOO_LARGE";
    private static final String REASON_REVOCATION_UNMAPPED = "REVOCATION_UNMAPPED";
    private static final String REASON_PLANNED_DUPLICATE = "PLANNED_DUPLICATE_KEY";
    private static final String REASON_SOURCE_ONLY_REVOKED = "SOURCE_ONLY_REVOKED";
    private static final String REASON_COPY_ROW_DIFFERS = "COPY_ROW_DIFFERS";
    private static final String REASON_COPY_ROW_CHANGED = "COPY_ROW_CHANGED";
    /** 체크포인트·누적 맵에 함께 남는 원천 읽기 개수 키(결과 종류가 아니다). 계정마다 그 계정의 행 수를 더한다. */
    static final String READ_ACCOUNT = "READ_ACCOUNT";
    static final String READ_CREDENTIAL = "READ_CREDENTIAL";
    static final String READ_EXTERNAL = "READ_EXTERNAL";

    /** 계정 하나의 결과. */
    public enum Outcome {
        /** 쓰기 모드에서 새로 썼다. */
        WRITTEN,
        /** dry-run에서 쓸 대상으로 판정했다. */
        WOULD_WRITE,
        /** 대상에 같은 항목이 모두 이미 있다. */
        ALREADY_LOADED,
        /** 대상에 항목이 있으나 값이 다르거나 일부만 있다. 사람이 판단한다. */
        MISMATCH,
        /** 원천에만 회수가 있다. 회수 상태가 아닌 대상을 회수로 바꾸지 않는다. */
        BLOCKED,
        /** 변환·검증 또는 회수 정보 부족으로 쓰지 않았다. */
        REJECTED
    }

    /** 적재 대상 테이블의 종류. 준비용은 0건 검사가 적용되고, 운영은 표식·겹침 검사만 한다. 기본값은 없다. */
    public enum PreloadKind { STAGING, OPERATING }

    public record Options(boolean writeEnabled, String toolVersion, int pageSize, PreloadKind kind,
                          List<MigratedItem> syntheticCopies) {
        public Options {
            Objects.requireNonNull(toolVersion, "toolVersion");
            Objects.requireNonNull(syntheticCopies, "syntheticCopies");
            syntheticCopies = List.copyOf(syntheticCopies);
            if (pageSize <= 0) {
                throw new IllegalArgumentException("pageSize must be positive");
            }
            if (writeEnabled) {
                Objects.requireNonNull(kind, "쓰기 실행은 준비용(STAGING)인지 운영(OPERATING)인지 명시해야 한다");
            }
        }

        /** 점검 실행. 준비용 0건 검사를 하지 않는다. 운영 점검 결과는 preloadCheck로 따로 받는다. */
        public static Options dryRun(String toolVersion) {
            return new Options(false, toolVersion, DEFAULT_PAGE_SIZE, null, List.of());
        }

        /** 쓰기 실행. 점검을 먼저 돌리고 통과하지 못하면 아무것도 쓰지 않는다. */
        public static Options write(String toolVersion, PreloadKind kind, List<MigratedItem> syntheticCopies) {
            return new Options(true, toolVersion, DEFAULT_PAGE_SIZE, kind, syntheticCopies);
        }
    }

    /** 계정 UUID와 결과·사유 이름만 담는다. 값은 담지 않는다. */
    public record AccountResult(UUID accountId, Outcome outcome, List<String> reasons) {
        public AccountResult {
            reasons = List.copyOf(reasons);
        }
    }

    /**
     * 실행 보고서. {@code runCounts}와 {@code results}는 이번 실행만 담는다. {@code cumulativeCounts}는 체크포인트에
     * 누적된 전체 결과와 원천 읽기 개수다(dry-run은 체크포인트를 읽지 않으므로 이번 실행과 같다).
     * {@code declaredStart}·{@code declaredEnd}는 실행 시작과 끝에 원천이 알려 준 총수다.
     */
    public record Report(String runId, boolean dryRun, boolean resumed, boolean readFromStart, boolean reachedEnd,
                         long processedThisRun, Map<String, Long> runCounts, Map<String, Long> cumulativeCounts,
                         List<AccountResult> results, Optional<SourceTotals> declaredStart,
                         Optional<SourceTotals> declaredEnd) {
        public Report {
            runCounts = Map.copyOf(runCounts);
            cumulativeCounts = Map.copyOf(cumulativeCounts);
            results = List.copyOf(results);
            Objects.requireNonNull(declaredStart, "declaredStart");
            Objects.requireNonNull(declaredEnd, "declaredEnd");
        }

        public long count(Outcome outcome) {
            return runCounts.getOrDefault(outcome.name(), 0L);
        }

        public long cumulative(Outcome outcome) {
            return cumulativeCounts.getOrDefault(outcome.name(), 0L);
        }

        /**
         * 완료 판정(fail-closed). 참이려면 모두 성립해야 한다.
         * <ul>
         *   <li>총수를 알고, 실행 시작과 끝의 총수가 같다(실행 도중 원천이 바뀌지 않았다).</li>
         *   <li>끝까지 읽었고, 계정 수가 0보다 크다.</li>
         *   <li>누적 읽기 개수(계정·자격 증명·외부 계정 행)가 총수와 같다(체크포인트 재개 포함).</li>
         *   <li>누적 기준으로 계정마다 쓰거나(WRITTEN) 이미 같다고 확인한(ALREADY_LOADED) 수가 총수와 같다.
         *       dry-run의 쓸 예정(WOULD_WRITE)도 같은 수에 든다.</li>
         *   <li>차단·거부·불일치(BLOCKED·REJECTED·MISMATCH)가 하나도 없다.</li>
         * </ul>
         */
        public boolean complete() {
            if (!reachedEnd || declaredStart.isEmpty() || !declaredStart.equals(declaredEnd)) {
                return false;
            }
            SourceTotals total = declaredStart.get();
            if (total.accounts() == 0L
                    || cumulativeCounts.getOrDefault(READ_ACCOUNT, 0L) != total.accounts()
                    || cumulativeCounts.getOrDefault(READ_CREDENTIAL, 0L) != total.credentials()
                    || cumulativeCounts.getOrDefault(READ_EXTERNAL, 0L) != total.externals()) {
                return false;
            }
            long accounted = cumulative(Outcome.WRITTEN) + cumulative(Outcome.WOULD_WRITE)
                    + cumulative(Outcome.ALREADY_LOADED);
            return accounted == total.accounts()
                    && cumulative(Outcome.BLOCKED) == 0L
                    && cumulative(Outcome.REJECTED) == 0L
                    && cumulative(Outcome.MISMATCH) == 0L;
        }

        /**
         * 전환 가능 판정. 읽기 시작 위치가 처음({@code readFromStart}, 커서가 빈 값)이어야 하고, {@link #complete()}이고,
         * 모든 계정이 이미 같은 값으로 적재되어 있을 때만 참이다. dry-run 여부는 보지 않는다. 쓰기 실행이라도 쓸 것이 없었다면
         * 참일 수 있고, dry-run도 {@link #complete()}가 참일 수 있다. 커서가 남아 이어 읽는 실행은 항상 거짓이다.
         */
        public boolean switchable() {
            return readFromStart && complete() && cumulative(Outcome.ALREADY_LOADED) == declaredStart.get().accounts();
        }
    }

    /** 실행 결과. {@code createdItems}는 이 실행이 실제로 쓴 항목만 담는다(메모리 안에서만 쓴다, 영속 원장은 없다). */
    public record RunResult(Report report, List<MigratedItem> createdItems, Optional<PreloadCheck> preload) {
        public RunResult {
            createdItems = List.copyOf(createdItems);
            Objects.requireNonNull(preload, "preload");
        }
    }

    /** 되돌리기 결과. 계정 단위로 적용·건너뜀을 나눠 보고한다. checkpointCleared는 체크포인트를 실제로 비웠을 때만 참이다. */
    public record RollbackReport(boolean applied, int accountsTargeted, int itemsTargeted,
                                 int accountsSkippedChanged, int accountsSkippedRevocationMarked,
                                 boolean checkpointCleared, int accountsAlreadyAbsent, int accountsWithLeftoverItems) {

        /** 완료는 적용됐고, 잔여 항목이 0이고, 바뀐 계정·회수 표식 계정 건너뛰기가 0일 때만 참이다. */
        public boolean complete() {
            return applied && accountsWithLeftoverItems == 0
                    && accountsSkippedChanged == 0 && accountsSkippedRevocationMarked == 0;
        }
    }

    private final IdentityItemConverter converter;
    private final IdentityMigrationVerifier verifier;
    private final Source source;
    private final Target target;
    private final RunStore checkpoints;
    private final int maxGroupItems;

    public IdentityTransferRunner(EmailIndexKeyer emailKeyer, Source source, Target target,
                                  RunStore checkpoints) {
        this(emailKeyer, source, target, checkpoints, DEFAULT_MAX_GROUP_ITEMS);
    }

    /** 묶음 상한을 바꾸는 생성자. 경계값 시험에만 쓴다. 운영 값은 {@link #DEFAULT_MAX_GROUP_ITEMS}다. */
    IdentityTransferRunner(EmailIndexKeyer emailKeyer, Source source, Target target,
                           RunStore checkpoints, int maxGroupItems) {
        this(emailKeyer, source, target, checkpoints, maxGroupItems, IdentityFinanceEntitlement.UNKNOWN_SOURCE);
    }

    /**
     * Finance 자격의 회수 판정을 주입하는 생성자(RPL-565 G-7). 운영 실행 명령은 판정을 주입하지 않으므로 기본 "모름"이다.
     * 회수 목록을 읽는 구현이 생기기 전까지 Finance 행이 있는 계정은 거부된다(계약 §3.19).
     */
    IdentityTransferRunner(EmailIndexKeyer emailKeyer, Source source, Target target,
                           RunStore checkpoints, int maxGroupItems, IdentityFinanceEntitlement.RevocationSource revocations) {
        // 실행 하나는 목록을 한 번만 읽는다(IdentityFinanceEntitlement.once).
        IdentityFinanceEntitlement.RevocationSource once = IdentityFinanceEntitlement.once(
                Objects.requireNonNull(revocations, "revocations"));
        this.converter = new IdentityItemConverter(Objects.requireNonNull(emailKeyer, "emailKeyer"), once);
        this.verifier = new IdentityMigrationVerifier(emailKeyer, once);
        this.source = Objects.requireNonNull(source, "source");
        this.target = Objects.requireNonNull(target, "target");
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
        if (maxGroupItems <= 0) {
            throw new IllegalArgumentException("maxGroupItems must be positive");
        }
        this.maxGroupItems = maxGroupItems;
    }

    public RunResult run(Options options) {
        return run(options, runId -> { });
    }

    /**
     * 실행한다. 실행 id는 쓰기 시작 전에 {@code runIdListener}로 먼저 알린다. 도중에 죽어도 호출자는 이 id로
     * 상태 항목의 표식을 찾아 되돌릴 수 있다. 이 id 외의 식별자(계정 값)는 알리지 않는다.
     */
    public RunResult run(Options options, Consumer<String> runIdListener) {
        return run(options, runIdListener, preload -> { });
    }

    /**
     * 실행한다. 적재 전 목록({@code preloadListener})은 실행 id보다 먼저, 첫 쓰기 전에 호출자에게 넘긴다.
     * 넘기다 실패하면 체크포인트도 쓰기도 일어나지 않는다. 쓰기 실행의 결과에는 같은 목록이 담긴다.
     */
    public RunResult run(Options options, Consumer<String> runIdListener, Consumer<PreloadCheck> preloadListener) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(runIdListener, "runIdListener");
        Objects.requireNonNull(preloadListener, "preloadListener");
        boolean write = options.writeEnabled();
        String runId = UUID.randomUUID().toString();
        if (!write) {
            return execute(options, runIdListener, preloadListener, runId, false);
        }
        // 잠금은 점검보다 먼저 잡고, 점검·체크포인트 읽기·기록·쓰기가 끝날 때까지 쥔다. 어디서든 실패하면 푼다.
        guarded("실행 잠금 잡기", () -> {
            checkpoints.acquireRunLock(runId);
            return null;
        });
        try {
            return execute(options, runIdListener, preloadListener, runId, true);
        } catch (RuntimeException e) {
            releaseRunLockAfterFailure(runId, e);
            throw e;
        }
    }

    private RunResult execute(Options options, Consumer<String> runIdListener, Consumer<PreloadCheck> preloadListener,
                              String runId, boolean write) {
        PreloadCheck check = null;
        if (write) {
            // 쓰기 실행은 점검을 스스로 먼저 돌린다. 통과하지 못하면 실행 id·체크포인트·쓰기 모두 바뀌지 않는다.
            check = preloadCheck(options.kind(), options.syntheticCopies());
            if (!check.report().clear()) {
                throw new RefusalBeforeWrite("PRELOAD_CHECK_FAILED", "적재 전 점검 실패: " + String.join(", ", check.report().reasons())
                        + ". 아무것도 쓰지 않았다");
            }
            preloadListener.accept(check);
        }
        // dry-run은 체크포인트를 읽지 않는다. 처음부터 끝까지 읽어야 전환 판정이 의미를 가진다.
        // 쓰기 실행은 원천·대상 식별값이 있어야 한다. 식별값은 체크포인트에 묶여, 다른 원천이나 다른 대상으로 재개하지 못한다.
        String sourceId = write ? guarded("원천 식별값 읽기", source::sourceIdentity) : "";
        String targetId = write ? guarded("대상 식별값 읽기", target::targetIdentity) : "";
        if (write && (sourceId == null || sourceId.isBlank() || targetId == null || targetId.isBlank())) {
            throw new TransferException("원천 또는 대상 식별값이 비어 있어 쓰기를 거절한다");
        }
        Optional<Checkpoint> saved = write ? guarded("체크포인트 읽기", checkpoints::load) : Optional.empty();
        if (write) {
            if (check.firstRun() != saved.isEmpty()) {
                throw new RefusalBeforeWrite("FIRST_RUN_CHECKPOINT_MISMATCH", "첫 실행 표시와 체크포인트가 어긋나 쓰기 전에 멈춘다. 아무것도 쓰지 않았다");
            }
            if (saved.isPresent()) {
                List<String> savedRuns = saved.get().runIds() == null ? List.of() : saved.get().runIds();
                if (saved.get().runIds() != null && !check.firstRun() && savedRuns.isEmpty()) {
                    throw new RefusalBeforeWrite("CHECKPOINT_NO_RUN_IDS", "체크포인트에 실행 id가 없어 재개를 거절한다");
                }
                RunStore.FirstRunLookup stale = guarded("되돌린 체크포인트 확인", () -> checkpoints.lookupFirstRun(savedRuns));
                // 표시가 하나라도 남은 체크포인트로는 이어 하지 않는다. 일부 표시만 저장된 경우도 여기서 막는다.
                boolean anyRolledMark = guarded("되돌린 표시 확인", () -> savedRuns.stream()
                        .anyMatch(id -> checkpoints.runInfo(id) != null && checkpoints.runInfo(id).rollbackGroup() != null));
                if (anyRolledMark || (stale.refusal() == null && stale.rollbackGroup() != null)) {
                    throw new RefusalBeforeWrite("ROLLED_CHECKPOINT_PRESENT", "되돌린 실행의 체크포인트가 남아 있어 이어 하지 않는다. 같은 되돌리기를 다시 실행해 체크포인트를 비운다");
                }
            }
        }
        String cursor = "";
        long processed = 0L;
        Map<String, Long> cumulative = new TreeMap<>();
        List<String> priorRuns = new ArrayList<>();
        if (saved.isPresent()) {
            Checkpoint checkpoint = saved.get();
            if (!options.toolVersion().equals(checkpoint.toolVersion())) {
                throw new RefusalBeforeWrite("CHECKPOINT_TOOL_VERSION", "체크포인트 도구 버전이 달라 재개를 거절한다");
            }
            // 옛 형식은 식별값과 실행 ID 목록이 없다. 자동으로 처음부터 시작하지 않고 멈춘다.
            if (checkpoint.sourceId() == null || checkpoint.targetId() == null || checkpoint.runIds() == null) {
                throw new RefusalBeforeWrite("LEGACY_CHECKPOINT", "옛 형식 체크포인트라 재개를 거절한다. 자동으로 처음부터 시작하지 않는다");
            }
            if (checkpoint.sourceId().isBlank() || checkpoint.targetId().isBlank()) {
                throw new RefusalBeforeWrite("CHECKPOINT_IDENTITY_EMPTY", "체크포인트 식별값이 비어 있어 재개를 거절한다");
            }
            if (!sourceId.equals(checkpoint.sourceId())) {
                throw new RefusalBeforeWrite("CHECKPOINT_SOURCE_MISMATCH", "체크포인트 원천이 달라 재개를 거절한다");
            }
            if (!targetId.equals(checkpoint.targetId())) {
                throw new RefusalBeforeWrite("CHECKPOINT_TARGET_MISMATCH", "체크포인트 대상이 달라 재개를 거절한다");
            }
            cursor = checkpoint.lastAccountId();
            processed = checkpoint.processed();
            cumulative.putAll(checkpoint.counts());
            priorRuns.addAll(checkpoint.runIds());
            if (cursor.isEmpty()) {
                // 끝까지 읽은 뒤의 재비교(또는 되돌리기로 위치가 처음으로 돌아간 뒤)는 이번 비교의 집계만 남긴다.
                // 이전 집계를 더하면 같은 계정이 두 번 세진다. 실행 ID 목록은 그대로 둔다.
                cumulative.clear();
                processed = 0L;
            }
        }
        if (write && !cursor.isEmpty() && !priorRuns.isEmpty()
                && guarded("끝 도달 표시 읽기", () -> checkpoints.reachedEnd(priorRuns.get(priorRuns.size() - 1)))) {
            // 끝까지 읽었지만 끝 위치 초기화 저장이 실패한 실행이다. 0건을 읽고 완료로 보고하지 않도록 처음부터 다시 비교한다.
            cursor = "";
            processed = 0L;
            cumulative.clear();
        }
        boolean readFromStart = cursor.isEmpty();
        Optional<SourceTotals> declaredStart = guarded("원천 총수 읽기", source::declaredTotals);

        List<AccountResult> results = new ArrayList<>();
        List<MigratedItem> created = new ArrayList<>();
        Set<String> plannedKeys = new HashSet<>();
        runIdListener.accept(runId);
        List<String> runIds = new ArrayList<>(priorRuns);
        runIds.add(runId);
        if (write) {
            // 첫 쓰기 전에 적재 전 목록, 실행 기록, 실행 id 색인을 저장한다(G-2). 하나라도 실패하면 아무것도 쓰지 않는다.
            PreloadCheck toStore = check;
            String firstId = toStore.firstRun() ? runId : priorRuns.get(0);
            guarded("실행 기록 저장", () -> {
                checkpoints.beginRun(runId, toStore.firstRun(), firstId, toStore.preloadCopies());
                return null;
            });
        }
        if (write) {
            // 첫 쓰기 전에 실행 ID 목록을 저장한다. 저장에 실패하면 아무것도 쓰지 않는다.
            Checkpoint start = new Checkpoint(cursor, processed, options.toolVersion(), cumulative, sourceId, targetId,
                    runIds);
            guarded("체크포인트 저장", () -> {
                checkpoints.save(start);
                return null;
            });
        }
        Map<String, Long> runCounts = new TreeMap<>();
        long processedThisRun = 0L;
        boolean reachedEnd = false;
        while (!reachedEnd) {
            String from = cursor;
            Snapshot page = guarded("원천 읽기", () -> source.readPage(from, options.pageSize()));
            validatePage(page, options.pageSize());
            if (page.accounts().isEmpty()) {
                reachedEnd = true;
                break;
            }
            for (AccountRow account : page.accounts()) {
                String id = account.id().toString();
                if (id.compareTo(cursor) <= 0) {
                    throw new TransferException("원천 정렬 위반: 계정 순서가 커서보다 뒤가 아니다");
                }
                AccountResult result = processAccount(account, page, options, runId, plannedKeys, created);
                results.add(result);
                processedThisRun++;
                processed++;
                runCounts.merge(result.outcome().name(), 1L, Long::sum);
                cumulative.merge(result.outcome().name(), 1L, Long::sum);
                // 읽기 개수는 계정마다 그 계정의 행 수만큼 더한다. 페이지 단위로 더하면 중간 중단 뒤 체크포인트와 어긋난다.
                cumulative.merge(READ_ACCOUNT, 1L, Long::sum);
                cumulative.merge(READ_CREDENTIAL, (long) credentialsOf(page, account.id()).size(), Long::sum);
                cumulative.merge(READ_EXTERNAL, (long) externalsOf(page, account.id()).size(), Long::sum);
                cursor = id;
                if (write) {
                    Checkpoint next = new Checkpoint(cursor, processed, options.toolVersion(), cumulative, sourceId,
                            targetId, runIds);
                    guarded("체크포인트 저장", () -> {
                        checkpoints.save(next);
                        return null;
                    });
                }
            }
        }
        if (write && reachedEnd) {
            // 끝까지 읽었으면 다음 쓰기 실행은 처음부터 다시 비교한다. 끝 커서를 남기면 0건을 읽고 완료로 보고한다.
            // 실행 id 목록은 남긴다.
            guarded("끝 도달 표시", () -> {
                checkpoints.markReachedEnd(runId);
                return null;
            });
            long endProcessed = processed;
            guarded("체크포인트 끝 표시 초기화", () -> {
                checkpoints.save(new Checkpoint("", endProcessed, options.toolVersion(), cumulative, sourceId, targetId, runIds));
                return null;
            });
        }
        Optional<SourceTotals> declaredEnd = guarded("원천 총수 읽기", source::declaredTotals);
        Report report = new Report(runId, !write, saved.isPresent(), readFromStart, reachedEnd, processedThisRun,
                runCounts, cumulative, results, declaredStart, declaredEnd);
        if (write) {
            guarded("실행 기록 종료", () -> {
                checkpoints.endRun(runId, runCounts);
                return null;
            });
        }
        return new RunResult(report, created, Optional.ofNullable(check));
    }

    /** 체크포인트가 없어도, 이 집합이 이미 함께 되돌려진 집합과 정확히 같으면 저장 기록만으로 같은 판정을 다시 낸다(설계 G-1). */
    private boolean alreadyRolledExactly(List<String> runIds) {
        RunStore.FirstRunLookup lookup = guarded("되돌린 집합 확인", () -> checkpoints.lookupFirstRun(runIds));
        return lookup.refusal() == null && lookup.rollbackGroup() != null;
    }

    /** 적용하는 되돌리기는 실행 잠금을 잡고 끝나면 푼다. 판정만 하는 dry-run은 잡지 않는다. */
    private <T> T withRollbackLock(boolean apply, java.util.function.Supplier<T> body) {
        if (!apply) {
            return body.get();
        }
        String owner = "rollback-" + UUID.randomUUID();
        guarded("되돌리기 잠금 잡기", () -> {
            checkpoints.acquireRunLock(owner);
            return null;
        });
        T result;
        try {
            result = body.get();
        } catch (RuntimeException failure) {
            try {
                checkpoints.releaseRunLock(owner);
            } catch (RuntimeException suppressed) {
                failure.addSuppressed(suppressed);
            }
            throw failure;
        }
        // 해제 명령은 조건 실패를 삼키므로(DynamoRunStore.releaseRunLock) 다시 읽어 누구의 잠금이 남았는지 본다.
        RunStore.LockInfo holder;
        try {
            try {
                checkpoints.releaseRunLock(owner);
            } catch (RuntimeException releaseFailed) {
                // 해제가 실패해도 잠금 상태를 다시 읽어 누구의 잠금인지 가린다.
            }
            holder = checkpoints.lockHolder();
        } catch (RuntimeException unknown) {
            throw new RollbackCompletedUnlockFailed(owner, result, RollbackCompletedUnlockFailed.UNKNOWN);
        }
        if (holder == null) {
            return result;
        }
        if (holder.owner() == null) {
            throw new RollbackCompletedUnlockFailed(owner, result, RollbackCompletedUnlockFailed.UNKNOWN);
        }
        if (holder.owner().equals(owner)) {
            // 이 되돌리기의 잠금이 남았다. 되돌리기 결과는 따로 알린다.
            throw new RollbackCompletedUnlockFailed(owner, result, RollbackCompletedUnlockFailed.MINE);
        }
        // 다른 실행이 그 사이 잠금을 잡았다. 이 되돌리기의 잠금은 이미 없으므로 결과는 그대로 둔다.
        return result;
    }

    private void releaseRunLockAfterFailure(String runId, RuntimeException failure) {
        try {
            checkpoints.releaseRunLock(runId);
        } catch (RuntimeException suppressed) {
            failure.addSuppressed(suppressed);
        }
    }

    /**
     * 이 실행이 만든 항목을 계정 단위로 되돌린다. 계정의 항목이 모두 이관 값과 같고, 계정 소속 항목이 그것뿐이며,
     * 회수 표식이 없을 때만 그 계정을 전부 지운다. 하나라도 어긋나면 그 계정은 하나도 지우지 않는다.
     * {@code apply}가 false면 지우지 않고 대상만 센다. 적용하면 체크포인트 위치를 처음으로 되돌리고, 완료일 때만 실행 id를 뺀다.
     */
    public RollbackReport rollback(List<MigratedItem> created, boolean apply) {
        return withRollbackLock(apply, () -> rollbackUnlocked(created, apply));
    }

    private RollbackReport rollbackUnlocked(List<MigratedItem> created, boolean apply) {
        RollbackReport report = rollbackAgainst(created, apply, null, null, null, true);
        if (apply && report.complete()) {
            boolean cleared = guarded("체크포인트 실행 id 제거", () -> removeRunsFromCheckpoint(runIdsOf(created)));
            return withCheckpointCleared(report, cleared);
        }
        return report;
    }

    /**
     * 되돌리기 전 확인. 체크포인트의 대상 식별값이 지금 대상과 다르면 거절한다. 대상이 없는 옛 형식 체크포인트는 막지 않는다.
     * 되돌리기는 표를 직접 비교해 지우므로 체크포인트가 없어도 안전하고, 막으면 되돌리기가 영영 안 된다.
     */
    private void rejectRollbackAgainstOtherTarget(boolean beforeReset) {
        Optional<Checkpoint> saved = guarded("체크포인트 읽기", checkpoints::load);
        if (saved.isEmpty() || saved.get().targetId() == null || saved.get().targetId().isBlank()) {
            return;
        }
        String current = guarded("대상 식별값 읽기", target::targetIdentity);
        if (!saved.get().targetId().equals(current)) {
            if (beforeReset) {
                throw new RefusalBeforeWrite("ROLLBACK_TARGET_MISMATCH", "체크포인트 대상이 달라 되돌리기를 거절한다. 아무것도 지우지 않았다");
            }
            // 위치 초기화 뒤에 나면 쓰기가 이미 일어났다. 거절(2)이 아니라 오류(3)로 알린다(계약 3.13 NOTE 3).
            throw new TransferException("되돌리기 중 대상이 바뀌었다. 체크포인트 위치는 이미 초기화됐다. 아무것도 지우지 않았다면 상태를 확인한다");
        }
    }

    /**
     * 되돌리기 본체. {@code firstScan}이 있으면 그 계정 묶음을 비교에 쓰고(스캔을 다시 하지 않는다), 없으면 한 번 읽는다.
     * {@code sourceAccountIds}가 있으면 적용 뒤 잔여 확인이 원천 계정 전체를 본다. 없으면 지운 계정만 본다.
     * 삭제 직전 확인은 어느 경우에도 {@link Target#deleteAccountGroupIfUnchanged}의 구역 재조회다.
     */
    private RollbackReport rollbackAgainst(List<MigratedItem> created, boolean apply,
                                           Map<String, List<MigratedItem>> firstScan, Set<String> sourceAccountIds,
                                           Map<String, String> outcomes, boolean resetPosition) {
        Objects.requireNonNull(created, "created");
        if (apply && resetPosition) {
            // 이 호출이 위치를 초기화하기 전이다. 다른 대상에 묶였으면 아무것도 지우지 않고 거절한다(거절 2, MINOR-4).
            // resetPosition이 false인 호출자(전체 되돌리기)는 초기화 전에 이미 같은 확인을 했다.
            rejectRollbackAgainstOtherTarget(true);
        }
        Map<String, List<MigratedItem>> byAccount = new LinkedHashMap<>();
        for (MigratedItem item : created) {
            String accountId = accountOf(item);
            if (accountId == null) {
                throw new TransferException("되돌리기 중단: 계정 소속을 알 수 없는 항목이 있다");
            }
            byAccount.computeIfAbsent(accountId, k -> new ArrayList<>()).add(item);
        }
        // 계정 묶음은 테이블을 한 번만 읽어 만든다. 계정마다 읽으면 읽기 횟수가 계정 수에 곱해진다.
        Map<String, List<MigratedItem>> groups = firstScan != null ? firstScan
                : byAccount.isEmpty() ? Map.of() : guarded("되돌리기 조회", target::scanAccountGroups);
        // 첫 삭제 전에 체크포인트 위치(커서·처리 수·집계)를 처음으로 되돌린다. 실행 id 목록은 남긴다.
        // 스캔과 비교가 끝난 뒤에 한다. 저장이 실패하면 아무것도 지우지 않고 중단한다.
        if (apply && resetPosition) {
            guarded("체크포인트 위치 초기화", () -> {
                resetCheckpointPosition();
                return null;
            });
        }
        int accountsTargeted = 0;
        List<String> deletedAccounts = new ArrayList<>();
        int itemsTargeted = 0;
        int changed = 0;
        int revocation = 0;
        int absent = 0;
        try {
            for (Map.Entry<String, List<MigratedItem>> entry : byAccount.entrySet()) {
                String accountId = entry.getKey();
                List<MigratedItem> expected = entry.getValue();
                List<MigratedItem> current = groups.getOrDefault(accountId, List.of());
                if (current.isEmpty()) {
                    // 이미 지워졌다(앞 되돌리기나 재실행). 지울 것이 없으므로 따로 센다.
                    absent++;
                    mark(outcomes, accountId, "ABSENT");
                    continue;
                }
                if (isCopyOnlyRemaining(current, expected)) {
                    // 이관 항목은 이미 지워지고 원래 있던 사본 행만 남았다(앞 되돌리기 뒤 재실행). 사본 행은 지우지 않으므로 이미 없는 것이다.
                    absent++;
                    mark(outcomes, accountId, "ABSENT");
                    continue;
                }
                List<MigratedItem> cmp = comparable(current, expected);
                if (cmp.stream().anyMatch(i -> isRevocationMarked(i) || isPendingFor(i, accountId))) {
                    revocation++;
                    mark(outcomes, accountId, "SKIPPED");
                    continue;
                }
                if (!sameItems(cmp, expected)) {
                    changed++;
                    mark(outcomes, accountId, "SKIPPED");
                    continue;
                }
                if (apply) {
                    boolean deleted = guarded("되돌리기 삭제", () -> target.deleteAccountGroupIfUnchanged(accountId, expected));
                    if (!deleted) {
                        changed++;
                        mark(outcomes, accountId, "SKIPPED");
                        continue;
                    }
                    deletedAccounts.add(accountId);
                    mark(outcomes, accountId, "DELETED");
                }
                accountsTargeted++;
                itemsTargeted += expected.size();
            }
        } catch (RuntimeException e) {
            if (!apply) {
                throw e;
            }
            // 삭제 도중 멈췄다. 이미 지운 수와 남은 항목 확인(스캔 1회 시도)을 메시지에 적는다. 원래 예외는 분류만 남기고 버린다.
            throw partialFailure(deletedAccounts, sourceAccountIds != null ? sourceAccountIds : byAccount.keySet(), e);
        }
        Set<String> checked = sourceAccountIds != null ? sourceAccountIds : byAccount.keySet();
        int leftover = apply ? leftoverAfterApply(deletedAccounts, checked) : 0;
        return new RollbackReport(apply, accountsTargeted, itemsTargeted, changed, revocation, false, absent, leftover);
    }

    /** 되돌리기 뒤 사본 행만 남은 계정인가. 기대 묶음의 사본 조건과 세 값이 같을 때만 참이다. */
    static boolean isCopyOnlyRemaining(List<MigratedItem> current, List<MigratedItem> expected) {
        if (current.size() != 1 || !isCopyCheck(current.get(0))) {
            return false;
        }
        Optional<MigratedItem> copy = expected.stream().filter(IdentityTransferRunner::isCopyCheck).findFirst();
        return copy.isPresent() && copyRowMatches(copy.get(), current.get(0));
    }

    /** 이관 전체 되돌리기 판정에서 사본 행을 비교하는 다섯 값. 적재 때 세 값 비교(COPY_CHECK_ATTRS)와 다르다. */
    static final List<String> COPY_JUDGE_ATTRS =
            List.of("version", "accountStatus", "devAiAccess", "revokedAfter", "mcpRevokedAfter");

    static boolean copyJudgeMatches(MigratedItem planned, MigratedItem now) {
        return COPY_JUDGE_ATTRS.stream().allMatch(a -> Objects.equals(planned.attribute(a), now.attribute(a)));
    }

    /** 이번 되돌리기가 만든 실행 id들(항목의 실행 표식). 표식이 없는 항목은 무시한다. */
    static Set<String> runIdsOf(List<MigratedItem> items) {
        Set<String> ids = new TreeSet<>();
        for (MigratedItem item : items) {
            if (item.attribute(RUN_ID_ATTR) instanceof String id) {
                ids.add(id);
            }
        }
        return ids;
    }

    static void mark(Map<String, String> outcomes, String accountId, String outcome) {
        if (outcomes != null) {
            outcomes.put(accountId, outcome);
        }
    }

    /**
     * 체크포인트의 위치(커서·처리 수·집계)를 처음으로 되돌려 저장한다. 실행 id 목록과 식별값은 그대로 둔다.
     * 다음 쓰기 실행은 처음부터 다시 비교한다(계약 3.2a·3.10). 목록이 없는 옛 형식이면 건드리지 않는다.
     */
    private void resetCheckpointPosition() {
        Optional<Checkpoint> saved = checkpoints.load();
        if (saved.isEmpty() || saved.get().runIds() == null) {
            return;
        }
        Checkpoint c = saved.get();
        checkpoints.save(new Checkpoint("", 0L, c.toolVersion(), Map.of(), c.sourceId(), c.targetId(), c.runIds()));
    }

    /**
     * 되돌리기가 끝나 완료라고 판정된 실행 id만 체크포인트 목록에서 뺀다. 남은 id가 없으면 체크포인트를 지운다.
     * 위치는 건드리지 않는다(삭제 전에 이미 초기화했다).
     */
    private boolean removeRunsFromCheckpoint(Set<String> rolledRunIds) {
        if (rolledRunIds.isEmpty()) {
            return false;
        }
        Optional<Checkpoint> saved = checkpoints.load();
        if (saved.isEmpty()) {
            return false;
        }
        Checkpoint c = saved.get();
        List<String> rest = c.runIds() == null ? List.of()
                : c.runIds().stream().filter(id -> !rolledRunIds.contains(id)).toList();
        if (rest.isEmpty()) {
            checkpoints.clear();
            return true;
        }
        checkpoints.save(new Checkpoint(c.lastAccountId(), c.processed(), c.toolVersion(), c.counts(),
                c.sourceId(), c.targetId(), rest));
        return false;
    }

    /** 실제로 체크포인트를 비운 경우에만 checkpointCleared가 참인 되돌리기 결과로 바꾼다. */
    private static RollbackReport withCheckpointCleared(RollbackReport r, boolean cleared) {
        return new RollbackReport(r.applied(), r.accountsTargeted(), r.itemsTargeted(), r.accountsSkippedChanged(),
                r.accountsSkippedRevocationMarked(), cleared, r.accountsAlreadyAbsent(), r.accountsWithLeftoverItems());
    }

    /** 적용 뒤 확인 스캔. 지운 계정(과 원천 계정 전체)을 가리키는 항목이 남은 계정 수. 실패하면 완료로 보고하지 않는다. */
    private int leftoverAfterApply(List<String> deletedAccounts, Set<String> sourceAccountIds) {
        Map<String, List<MigratedItem>> after;
        try {
            after = target.scanAccountGroups();
        } catch (RuntimeException e) {
            throw new TransferException("되돌리기 뒤 확인 스캔 실패(" + diagnosis(e) + "): 이미 " + deletedAccounts.size()
                    + "개 계정을 지운 뒤라 완료로 보고하지 않는다. 재실행으로 상태를 다시 확인한다");
        }
        return countLeftoverAccounts(after, deletedAccounts, sourceAccountIds);
    }

    /**
     * 상태 항목이 없는데 항목이 남은 계정 수. 대상은 지운 계정과 원천 계정 전체다. 원천에 없는 계정은 세지 않는다(한계).
     * 원천 계정 전체를 보는 이유: 앞 실행이 A를 지우고 K를 남긴 뒤 뒤 실행이 A를 대상에서 빼도, A는 원천에 있으므로 K가 잡힌다.
     */
    static int countLeftoverAccounts(Map<String, List<MigratedItem>> groups, List<String> deletedAccounts,
                                     Set<String> sourceAccountIds) {
        Set<String> checked = new HashSet<>(deletedAccounts);
        if (sourceAccountIds != null) {
            checked.addAll(sourceAccountIds);
        }
        Set<String> deleted = new HashSet<>(deletedAccounts);
        int count = 0;
        for (String id : checked) {
            List<MigratedItem> items = groups.getOrDefault(id, List.of());
            // 잔여는 이 계정 소속이거나 소속을 알 수 없는 항목이 있고, 이 계정 자신의 상태 항목이 없을 때다.
            // 다른 계정 소속 항목이 값에 이 계정 UUID를 가진 것만으로는 세지 않는다.
            boolean ownOrUnknown = items.stream().anyMatch(i -> accountOf(i) == null || id.equals(accountOf(i)));
            boolean ownStatus = items.stream().anyMatch(i -> i.table() == Table.ACCOUNT_STATUS && id.equals(accountOf(i)));
            // 사본 행은 지우지 않으므로 상태 행이 남는 것은 정상이다. 이번 되돌리기가 지운 계정에 상태 행 밖의 항목이 남으면 미완료다.
            boolean ownNonStatusAfterDelete = deleted.contains(id)
                    && items.stream().anyMatch(i -> i.table() != Table.ACCOUNT_STATUS && id.equals(accountOf(i)));
            if ((ownOrUnknown && !ownStatus) || ownNonStatusAfterDelete) {
                count++;
            }
        }
        return count;
    }

    private TransferException partialFailure(List<String> deletedAccounts, Set<String> sourceAccountIds,
                                             RuntimeException original) {
        String check;
        try {
            // 확인 스캔은 한 번만 시도한다. 실패하면 그 분류만 적고, 예외 객체는 어디에도 붙이지 않는다.
            check = "남은 항목이 있는 계정 " + countLeftoverAccounts(target.scanAccountGroups(), deletedAccounts, sourceAccountIds) + "개";
        } catch (RuntimeException scanFailure) {
            check = "확인 실패(확인 스캔: " + diagnosis(scanFailure) + ")";
        }
        // 저장소 어댑터가 던진 TransferException은 값 없는 고정 문구(클래스 이름 포함)이므로 그 문구를 쓴다.
        String cause = original instanceof TransferException ? original.getMessage() : diagnosis(original);
        return new TransferException("되돌리기 중단(" + cause + "): 이미 " + deletedAccounts.size()
                + "개 계정을 지웠다. " + check + ". 완료로 보고하지 않는다. 재실행으로 상태를 다시 확인한다");
    }

    /**
     * 이관 전체 되돌리기 판정 결과. {@code reasons}가 비어 있을 때만 완료다. 사유 코드는 계정 식별자 없이 종류만 담는다.
     */
    public record WholeRollbackReport(boolean applied, int runIdCount, int accountsWithMarker, int accountsNotInSource,
                                      int accountsUnverifiable, int copyRowsExpected, int copyRowsRemaining,
                                      boolean checkpointCleared, RollbackReport rollback, List<RunSummary> runs,
                                      List<String> reasons) {
        public WholeRollbackReport {
            runs = List.copyOf(runs);
            reasons = List.copyOf(reasons);
        }

        public boolean complete() {
            return reasons.isEmpty();
        }
    }

    /** 실행 id별 결과. 계정 식별자 없이 개수만 담는다. */
    public record RunSummary(String runId, int markedAccounts, int deleted, int skipped, int alreadyAbsent) {
    }

    /**
     * 이관 전체 되돌리기 판정(계약 3.10). 실행 id 목록이 표식으로 남긴 계정을 원천 값으로 다시 만들어 되돌리고,
     * 적용 뒤 목록 밖 표식, 사본 행 집합, 원천 읽기 완료를 확인한다. 사유가 하나도 없을 때만 완료이며, 그때만 체크포인트 목록을 비운다.
     * 목록이 비었거나 빈 값을 담으면 예외이고 아무것도 지우지 않는다.
     */
    public WholeRollbackReport rollbackAllRuns(List<String> runIds, PreloadCheck check,
                                               Source source, int pageSize, boolean apply, boolean allowOperatorList) {
        return withRollbackLock(apply, () -> rollbackAllRunsUnlocked(runIds, check, source, pageSize, apply, allowOperatorList));
    }

    private WholeRollbackReport rollbackAllRunsUnlocked(List<String> runIds, PreloadCheck check,
                                                        Source source, int pageSize, boolean apply, boolean allowOperatorList) {
        if (runIds == null || runIds.isEmpty() || runIds.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new RollbackRefusal("RUN_ID_LIST_EMPTY", "실행 id 목록이 비었거나 빈 값을 담았다. 아무것도 지우지 않는다");
        }
        if (runIds.stream().anyMatch(id -> id.contains(","))) {
            throw new RollbackRefusal("RUN_ID_FORMAT", "실행 id에 쉼표가 있다. 아무것도 지우지 않는다");
        }
        Objects.requireNonNull(check, "check");
        if (!check.firstRun() || !check.report().clear()) {
            throw new RollbackRefusal("CHECK_NOT_PASSED", "적재 전 목록이 체크포인트 없는 첫 실행에서 나왔고 점검을 통과한 것이 아니다. 아무것도 지우지 않는다");
        }
        if (apply) {
            RunStore.FirstRunLookup lookup = guarded("되돌리기 판정 읽기", () -> checkpoints.lookupFirstRun(runIds));
            if (lookup.refusal() != null) {
                throw new RollbackRefusal("LOOKUP_" + lookup.refusal(), "되돌리기를 거절한다(" + lookup.refusal() + "). 아무것도 지우지 않는다");
            }
            if (!lookup.copies().equals(check.preloadCopies())) {
                throw new RollbackRefusal("PRELOAD_LIST_MISMATCH", "적재 전 목록이 저장된 첫 실행 목록과 다르다. 아무것도 지우지 않는다");
            }
        }
        List<MigratedItem> preloadCopies = check.preloadCopies();
        Objects.requireNonNull(source, "source");
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive");
        }
        Set<String> listed = new TreeSet<>(runIds);
        Map<String, MigratedItem> preload = new TreeMap<>();
        for (MigratedItem copy : preloadCopies) {
            String id = copy == null ? null : accountOf(copy);
            if (id == null || !isCopyCheck(copy) || preload.put(id, copy) != null) {
                throw new RollbackRefusal("COPY_LIST_INVALID", "적재 전 사본 목록이 잘못됐다(계정 없음, 사본 행 아님, 중복). 아무것도 지우지 않는다");
            }
        }
        if (apply) {
            // 실행 id 목록은 체크포인트에 저장된 목록과 같아야 한다. 저장이 없으면 운영자 목록은 명시 옵션일 때만 쓴다.
            Optional<Checkpoint> saved = guarded("체크포인트 읽기", checkpoints::load);
            if (saved.isPresent() && saved.get().runIds() != null) {
                if (!new TreeSet<>(saved.get().runIds()).equals(listed)) {
                    throw new RollbackRefusal("RUN_LIST_MISMATCH", "실행 id 목록이 체크포인트에 저장된 목록과 다르다. 아무것도 지우지 않는다");
                }
            } else if (!allowOperatorList && !alreadyRolledExactly(runIds)) {
                throw new RollbackRefusal("CHECKPOINT_LIST_MISSING", "체크포인트 실행 id 목록이 없다. 운영자 목록은 명시 옵션일 때만 쓴다. 아무것도 지우지 않는다");
            }
        }
        // 1) 대상 계정 묶음을 한 번 읽는다. 목록 실행 표식이 붙은 계정과 그 실행 id를 모은다.
        Map<String, List<MigratedItem>> groups = guarded("되돌리기 조회", target::scanAccountGroups);
        Map<String, Set<String>> markers = new TreeMap<>();
        int unverifiable = 0;
        int sourceUnconvertible = 0;
        for (List<MigratedItem> group : groups.values()) {
            for (MigratedItem item : group) {
                if (item.attribute(RUN_ID_ATTR) instanceof String marker && listed.contains(marker)) {
                    String owner = accountOf(item);
                    if (owner == null) {
                        unverifiable++;
                        continue;
                    }
                    markers.computeIfAbsent(owner, k -> new TreeSet<>()).add(marker);
                }
            }
        }
        // 2) 원천을 끝까지 읽는다. 표식 계정은 기대 묶음을 만든다. 모든 원천 계정은 변환이 되어야 하고(실패는 완료가 아님),
        //    변환한 identity 키를 모아 적용 뒤 강한 일관성 GetItem으로 확인한다.
        Map<String, List<MigratedItem>> expectedByAccount = new TreeMap<>();
        Set<String> sourceIds = new TreeSet<>();
        Set<String> seen = new HashSet<>();
        List<MigratedItem> sourceIdentityKeys = new ArrayList<>();
        String cursor = "";
        while (true) {
            String from = cursor;
            Snapshot page = guarded("원천 읽기", () -> source.readPage(from, pageSize));
            validatePage(page, pageSize);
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
                boolean candidate = markers.containsKey(id);
                if (candidate) {
                    seen.add(id);
                }
                Snapshot single = new Snapshot(List.of(account), credentialsOf(page, account.id()), externalsOf(page, account.id()));
                SourceConversion converted = convertSource(single);
                ConversionResult conversion = converted.conversion();
                if (!conversion.issues().isEmpty()) {
                    sourceUnconvertible++;
                    continue;
                }
                if (!converted.verified()) {
                    unverifiable++;
                    continue;
                }
                conversion.items().stream().filter(i -> i.table() == Table.IDENTITY).forEach(sourceIdentityKeys::add);
                if (!candidate) {
                    continue;
                }
                Set<String> ids = markers.get(id);
                if (ids.size() != 1) {
                    unverifiable++;
                    continue;
                }
                String runId = ids.iterator().next();
                String origin = originOf(groups.get(id), runId);
                List<MigratedItem> group = origin == null ? null : withRunMarker(conversion.items(), runId, origin);
                if (group == null) {
                    unverifiable++;
                    continue;
                }
                expectedByAccount.put(id, group);
            }
        }
        int notInSource = markers.size() - seen.size();
        // 3) 적용이면 첫 삭제 전에 체크포인트 위치를 처음으로 되돌린다(실행 id 목록은 남긴다). 기존 비교·조건부 삭제로 지운다.
        Map<String, String> outcomes = new TreeMap<>();
        if (apply) {
            rejectRollbackAgainstOtherTarget(true);
            guarded("체크포인트 위치 초기화", () -> {
                resetCheckpointPosition();
                return null;
            });
        }
        List<MigratedItem> expected = new ArrayList<>();
        expectedByAccount.values().forEach(expected::addAll);
        RollbackReport rollback = rollbackAgainst(expected, apply, groups, sourceIds, outcomes, false);
        // 4) 적용 뒤 대상을 다시 읽어 판정한다. 목록 밖 표식, 목록 표식 잔여, 원천 계정의 identity 잔여, 사본 행 집합, 키 확인.
        Map<String, List<MigratedItem>> after = apply ? guarded("확인 스캔", target::scanAccountGroups) : groups;
        int outsideAccounts = 0;
        int listedLeftAccounts = 0;
        boolean unknownOwner = false;
        Set<String> remainingCopies = new TreeSet<>();
        for (Map.Entry<String, List<MigratedItem>> group : after.entrySet()) {
            boolean outside = false;
            boolean listedLeft = false;
            for (MigratedItem item : group.getValue()) {
                Object marker = item.attribute(RUN_ID_ATTR);
                if (marker instanceof String s && listed.contains(s)) {
                    listedLeft = true;
                } else if (marker != null) {
                    outside = true;
                }
                if (isCopyCheck(item)) {
                    remainingCopies.add(group.getKey());
                }
                if (item.table() == Table.IDENTITY && accountOf(item) == null && sourceIds.contains(group.getKey())) {
                    unknownOwner = true;
                }
            }
            if (outside) {
                outsideAccounts++;
            }
            if (listedLeft) {
                listedLeftAccounts++;
            }
        }
        int accountItemsLeft = 0;
        for (String id : sourceIds) {
            boolean left = after.getOrDefault(id, List.of()).stream().anyMatch(i -> i.table() == Table.IDENTITY
                    && (accountOf(i) == null || id.equals(accountOf(i))));
            if (left) {
                accountItemsLeft++;
            }
        }
        int sourceKeysLeft = 0;
        if (apply) {
            for (MigratedItem key : sourceIdentityKeys) {
                if (guarded("원천 키 확인", () -> target.get(Table.IDENTITY, key.pk(), key.sk())).isPresent()) {
                    sourceKeysLeft++;
                }
            }
        }
        int copyMissingOrChanged = 0;
        for (Map.Entry<String, MigratedItem> planned : preload.entrySet()) {
            Optional<MigratedItem> now = after.getOrDefault(planned.getKey(), List.of()).stream()
                    .filter(IdentityTransferRunner::isCopyCheck).findFirst();
            if (now.isEmpty() || !copyJudgeMatches(planned.getValue(), now.get())) {
                copyMissingOrChanged++;
            }
        }
        int copyUnlisted = (int) remainingCopies.stream()
                .filter(id -> sourceIds.contains(id) && !preload.containsKey(id)).count();
        int copyRemaining = (int) remainingCopies.stream().filter(sourceIds::contains).count();
        // 5) 실행별 결과(계정 식별자 없이 개수만).
        Map<String, int[]> perRun = new TreeMap<>();
        for (String runId : listed) {
            perRun.put(runId, new int[4]);
        }
        for (Map.Entry<String, Set<String>> owned : markers.entrySet()) {
            String outcome = outcomes.get(owned.getKey());
            for (String runId : owned.getValue()) {
                int[] counts = perRun.get(runId);
                counts[0]++;
                if ("DELETED".equals(outcome)) {
                    counts[1]++;
                } else if ("ABSENT".equals(outcome)) {
                    counts[3]++;
                } else {
                    counts[2]++;
                }
            }
        }
        List<RunSummary> runs = new ArrayList<>();
        perRun.forEach((runId, c) -> runs.add(new RunSummary(runId, c[0], c[1], c[2], c[3])));
        // 6) 사유가 하나라도 있으면 완료가 아니다. 완료일 때만 실행 id 목록을 비운다.
        List<String> reasons = new ArrayList<>();
        if (!apply) {
            reasons.add("NOT_APPLIED");
        } else if (!rollback.complete()) {
            reasons.add("ROLLBACK_INCOMPLETE");
        }
        if (notInSource > 0) {
            reasons.add("NOT_IN_SOURCE");
        }
        if (unverifiable > 0) {
            reasons.add("UNVERIFIABLE");
        }
        if (sourceUnconvertible > 0) {
            reasons.add("SOURCE_UNCONVERTIBLE");
        }
        if (outsideAccounts > 0) {
            reasons.add("MARKER_OUTSIDE_LIST");
        }
        if (listedLeftAccounts > 0) {
            reasons.add("RUN_MARKER_LEFT");
        }
        if (accountItemsLeft > 0) {
            reasons.add("ACCOUNT_ITEMS_LEFT");
        }
        if (unknownOwner) {
            reasons.add("UNKNOWN_OWNER_ITEM");
        }
        if (sourceKeysLeft > 0) {
            reasons.add("SOURCE_KEY_LEFT");
        }
        if (copyMissingOrChanged > 0) {
            reasons.add("COPY_MISSING_OR_CHANGED");
        }
        if (copyUnlisted > 0) {
            reasons.add("COPY_UNLISTED");
        }
        boolean cleared = false;
        if (reasons.isEmpty()) {
            if (apply) {
                Map<String, Long> result = new TreeMap<>();
                result.put("accountsTargeted", (long) rollback.accountsTargeted());
                result.put("itemsTargeted", (long) rollback.itemsTargeted());
                result.put("accountsAlreadyAbsent", (long) rollback.accountsAlreadyAbsent());
                guarded("되돌린 실행 표시", () -> {
                    checkpoints.markRolledBack(runIds, result);
                    return null;
                });
            }
            guarded("체크포인트 초기화", () -> {
                checkpoints.clear();
                return null;
            });
            cleared = true;
        }
        return new WholeRollbackReport(apply, listed.size(), markers.size(), notInSource, unverifiable,
                preload.size(), copyRemaining, cleared, rollback, runs, reasons);
    }

    /** 메모리 목록 없이 되돌리기. 복구 결과: 표식으로 찾은 계정 수, 원천에 없는 계정 수, 다시 만들 수 없는 계정 수, 되돌리기 결과. */
    public record RecoveryReport(int accountsWithMarker, int accountsNotInSource, int accountsUnverifiable,
                                 RollbackReport rollback) {

        /**
         * 표식 계정 전부가 이번 실행에서 지워졌거나(지운 수) 이미 없었다(이미 없는 수)는 뜻이다. 되돌리기가 완료였고({@link RollbackReport#complete()})
         * 두 수의 합이 표식 계정 수와 같을 때만 참이다. dry-run, 잔여 항목, 건너뛴 계정, 검증 못 한 계정이 있으면 거짓이다.
         */
        public boolean fullyRolledBack() {
            return rollback.complete()
                    && rollback.accountsTargeted() + rollback.accountsAlreadyAbsent() == accountsWithMarker;
        }
    }

    /**
     * 메모리 목록을 잃은 뒤(프로세스 중단)의 되돌리기. 상태 항목의 실행 표식({@code xferRunId})으로 이 실행이 쓴 계정을 찾고,
     * 원천에서 같은 묶음을 다시 만들어 {@link #rollback}과 같은 안전 조건(전체 비교, 바뀐 계정 건너뛰기, 조건부 삭제)으로 되돌린다.
     * 스캔은 계정 묶음 읽기 1회(두 테이블 2 스캔)와 적용 뒤 잔여 확인 1회(2 스캔)로 4회다. 계정 수와 무관하다.
     *
     * <ul>
     *   <li>실행 id가 비었으면 {@link IllegalArgumentException}이다. 아무것도 지우지 않는다.</li>
     *   <li>대상 조회가 끊기면 예외다. 일부만 보고 되돌리지 않는다.</li>
     *   <li>표식 계정이 0건이면 예외다. 그 메시지에는 상태 항목 없이 남은 항목이 있는 원천 계정 수도 적는다.</li>
     *   <li>원천에 없거나 원천 값으로 다시 만들 수 없는 표식 계정은 지우지 않고 수만 보고한다.</li>
     *   <li>원천에 있는 계정 중 상태 항목 없이 항목이 남은 계정이 있으면 완료가 아니다. 원천에 없는 계정은 이 방식으로 찾지 못한다(계약 3.8).</li>
     * </ul>
     */
    public RecoveryReport rollbackRun(String runId, Source source, int pageSize, boolean apply) {
        return withRollbackLock(apply, () -> rollbackRunUnlocked(runId, source, pageSize, apply));
    }

    private RecoveryReport rollbackRunUnlocked(String runId, Source source, int pageSize, boolean apply) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("실행 id가 비었다. 아무것도 지우지 않는다");
        }
        Objects.requireNonNull(source, "source");
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive");
        }
        // 1) 계정 묶음을 한 번 읽는다(스캔 2회). 같은 결과를 되돌리기 비교에도 쓴다. 삭제 직전 구역 재조회가 최종 확인이다.
        Map<String, List<MigratedItem>> groups = guarded("되돌리기 조회", target::scanAccountGroups);
        Set<String> candidates = new TreeSet<>();
        for (Map.Entry<String, List<MigratedItem>> group : groups.entrySet()) {
            for (MigratedItem item : group.getValue()) {
                // 후보는 상태 항목 자신의 계정이다. 묶음 키(값에 나온 UUID)로 고르면 다른 계정 UUID를 가진 상태 항목이 엉뚱한 계정을 후보로 만든다.
                // 표식은 상태 항목(새로 만든 계정)이나 PROFILE(사본 행 계정)에 있다.
                if (runId.equals(item.attribute(RUN_ID_ATTR))) {
                    candidates.add(accountOf(item));
                }
            }
        }
        // 2) 원천을 끝까지 읽어 표식 계정의 기대 묶음을 다시 만들고, 원천 계정 전체를 잔여 확인용으로 모은다.
        Map<String, List<MigratedItem>> expectedByAccount = new TreeMap<>();
        Set<String> sourceIds = new TreeSet<>();
        Set<String> seen = new HashSet<>();
        int unverifiable = 0;
        String cursor = "";
        while (true) {
            String from = cursor;
            Snapshot page = guarded("원천 읽기", () -> source.readPage(from, pageSize));
            validatePage(page, pageSize);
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
                if (!candidates.contains(id)) {
                    continue;
                }
                seen.add(id);
                Snapshot single = new Snapshot(List.of(account), credentialsOf(page, account.id()), externalsOf(page, account.id()));
                ConversionResult conversion = converter.convert(single);
                if (!conversion.issues().isEmpty() || !verifier.verify(single, conversion).passed()) {
                    unverifiable++;
                    continue;
                }
                String origin = originOf(groups.get(id), runId);
                List<MigratedItem> group = origin == null ? null : withRunMarker(conversion.items(), runId, origin);
                if (group == null) {
                    unverifiable++;
                    continue;
                }
                expectedByAccount.put(id, group);
            }
        }
        if (candidates.isEmpty()) {
            int orphans = countLeftoverAccounts(groups, List.of(), sourceIds);
            throw new TransferException("실행 표식이 붙은 계정이 없다. 대상 0건은 되돌리기 성공이 아니다"
                    + (orphans > 0 ? ". 다만 상태 항목 없이 남은 항목이 있는 원천 계정이 " + orphans + "개 있어 완료가 아니다" : ""));
        }
        int notInSource = candidates.size() - seen.size();
        // 3) 기대 묶음이 있는 계정만 되돌리기에 넘긴다. 첫 스캔 결과와 원천 계정 전체를 그대로 쓴다.
        List<MigratedItem> expected = new ArrayList<>();
        expectedByAccount.values().forEach(expected::addAll);
        RollbackReport rollback = rollbackAgainst(expected, apply, groups, sourceIds, null, true);
        RecoveryReport recovery = new RecoveryReport(candidates.size(), notInSource, unverifiable, rollback);
        if (apply && recovery.fullyRolledBack()) {
            boolean cleared = guarded("체크포인트 실행 id 제거", () -> removeRunsFromCheckpoint(Set.of(runId)));
            return new RecoveryReport(recovery.accountsWithMarker(), recovery.accountsNotInSource(),
                    recovery.accountsUnverifiable(), withCheckpointCleared(rollback, cleared));
        }
        return recovery;
    }

    private AccountResult processAccount(AccountRow account, Snapshot page, Options options, String runId,
                                         Set<String> plannedKeys, List<MigratedItem> created) {
        UUID id = account.id();
        boolean sourceRevoked = REVOKED.equals(account.devAiAccess());
        Snapshot single = new Snapshot(List.of(account), credentialsOf(page, id), externalsOf(page, id));
        ConversionResult conversion = converter.convert(single);
        List<String> issueCodes = conversion.issues().stream().map(i -> i.code().name()).distinct().toList();

        // 회수 차단은 변환 이슈보다 먼저 본다. 원천이 회수이고 대상이 회수가 아니면 이슈가 있어도 전환 차단이다.
        if (sourceRevoked) {
            Optional<MigratedItem> status = guarded("대상 읽기",
                    () -> target.get(Table.ACCOUNT_STATUS, id.toString(), null));
            if (status.isPresent() && !REVOKED.equals(status.get().attribute("devAiAccess"))) {
                return new AccountResult(id, Outcome.BLOCKED, reasons(REASON_SOURCE_ONLY_REVOKED, issueCodes));
            }
        }
        if (!issueCodes.isEmpty()) {
            return new AccountResult(id, Outcome.REJECTED, issueCodes);
        }
        VerificationReport verification = verifier.verify(single, conversion);
        if (!verification.passed()) {
            List<String> reasons = verification.violations().stream().map(i -> i.code().name()).distinct().toList();
            for (var violation : verification.violations()) {
                if (ABORT_CODES.contains(violation.code())) {
                    throw new TransferException("실행 중단: 검증 코드 " + violation.code().name());
                }
            }
            return new AccountResult(id, Outcome.REJECTED, reasons);
        }

        List<MigratedItem> planned = conversion.items();
        List<String> keys = planned.stream().map(IdentityTransferRunner::keyOf).toList();
        List<Optional<MigratedItem>> current = new ArrayList<>();
        for (MigratedItem item : planned) {
            current.add(guarded("대상 읽기", () -> target.get(item.table(), item.pk(), item.sk())));
        }
        long present = current.stream().filter(Optional::isPresent).count();

        if (present == 0) {
            if (planned.size() > maxGroupItems) {
                return new AccountResult(id, Outcome.REJECTED, List.of(REASON_GROUP_TOO_LARGE));
            }
            if (sourceRevoked && !revocationComplete(planned)) {
                return new AccountResult(id, Outcome.REJECTED, List.of(REASON_REVOCATION_UNMAPPED));
            }
            if (new HashSet<>(keys).size() != keys.size() || keys.stream().anyMatch(plannedKeys::contains)) {
                return new AccountResult(id, Outcome.REJECTED, List.of(REASON_PLANNED_DUPLICATE));
            }
            if (!options.writeEnabled()) {
                plannedKeys.addAll(keys);
                return new AccountResult(id, Outcome.WOULD_WRITE, List.of());
            }
            // 표식은 상태 항목에 함께 쓴다. 별도 항목이 없어서 묶음 크기가 늘지 않고 원자성도 그대로다.
            List<MigratedItem> group = withRunMarker(planned, runId, ORIGIN_CREATED);
            if (group == null) {
                return new AccountResult(id, Outcome.REJECTED, List.of("STATUS_VERSION_MISSING"));
            }
            try {
                target.writeAllIfAbsent(group);
            } catch (RuntimeException e) {
                // 응답이 유실됐을 수도 있다. 값이 섞일 수 있어 원인 예외는 연결하지 않는다. 재개하면 다시 비교한다.
                throw new TransferException("쓰기 결과를 확인하지 못했다. 재개하면 다시 비교한다");
            }
            plannedKeys.addAll(keys);
            created.addAll(group);
            return new AccountResult(id, Outcome.WRITTEN, List.of());
        }

        if (sourceRevoked) {
            int statusIndex = indexOfStatus(planned);
            Optional<MigratedItem> status = statusIndex < 0 ? Optional.empty() : current.get(statusIndex);
            if (status.isEmpty() || !REVOKED.equals(status.get().attribute("devAiAccess"))) {
                return new AccountResult(id, Outcome.BLOCKED, List.of(REASON_SOURCE_ONLY_REVOKED));
            }
        }
        int statusIndex = indexOfStatus(planned);
        int profileIndex = indexOfProfile(planned);
        if (statusIndex >= 0 && current.get(statusIndex).isPresent()) {
            if (present == 1) {
                return copyRowLoad(id, planned, current.get(statusIndex).get(), statusIndex, sourceRevoked,
                        plannedKeys, options, runId, created);
            }
            if (profileIndex >= 0 && current.get(profileIndex).isPresent()
                    && ORIGIN_COPY.equals(current.get(profileIndex).get().attribute(ORIGIN_ATTR))) {
                return copyRowAlreadyLoaded(id, planned, current, statusIndex);
            }
        }
        boolean allEqual = present == planned.size();
        for (int i = 0; allEqual && i < planned.size(); i++) {
            // 실행 표식은 내용이 아니므로 비교에서 뺀다. 표식이 없으면(런타임이 덮어씀) 같은 값이어도 아래 되돌리기에서 건너뛴다.
            allEqual = current.get(i).isPresent() && withoutRunMarker(current.get(i).get()).equals(planned.get(i));
        }
        return new AccountResult(id, allEqual ? Outcome.ALREADY_LOADED : Outcome.MISMATCH, List.of());
    }

    static void validatePage(Snapshot page, int limit) {
        if (page.accounts().size() > limit) {
            throw new TransferException("원천 페이지 크기 초과");
        }
        Set<UUID> ids = new HashSet<>();
        for (AccountRow account : page.accounts()) {
            ids.add(account.id());
        }
        boolean orphan = page.credentials().stream().anyMatch(c -> !ids.contains(c.accountId()))
                || page.externals().stream().anyMatch(e -> !ids.contains(e.accountId()));
        if (orphan) {
            throw new TransferException("원천 페이지에 소속 계정이 없는 행이 있어 중단한다");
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

    /**
     * 계정 묶음의 상태 항목에 실행 표식을 붙인 묶음. 쓰기와 복구 기대 값이 같은 함수를 쓴다.
     * 상태 항목이나 버전이 없으면 null이다.
     */
    static List<MigratedItem> withRunMarker(List<MigratedItem> planned, String runId, String origin) {
        int statusIndex = indexOfStatus(planned);
        int profileIndex = indexOfProfile(planned);
        if (statusIndex < 0 || profileIndex < 0) {
            return null;
        }
        MigratedItem status = planned.get(statusIndex);
        Object writtenVersion = status.attribute("version");
        if (writtenVersion == null) {
            return null;
        }
        List<MigratedItem> group = new ArrayList<>(planned);
        // 표식은 PROFILE에 항상 붙인다. 새로 만든 상태 행에는 같은 표식을 함께 붙인다. 사본 행은 쓰지 않으므로 세 값 조건만 남긴다.
        group.set(profileIndex, planned.get(profileIndex).with(RUN_ID_ATTR, runId).with(ORIGIN_ATTR, origin));
        if (ORIGIN_CREATED.equals(origin)) {
            group.set(statusIndex, status.with(RUN_ID_ATTR, runId).with(RUN_VERSION_ATTR, writtenVersion));
        } else if (ORIGIN_COPY.equals(origin)) {
            group.set(statusIndex, copyCheckOf(status));
        } else {
            return null;
        }
        return group;
    }

    /** 실행 표식을 뺀 항목. 내용 비교(이미 같음, 재비교)에 쓴다. PROFILE의 출처 표식도 뺀다. */
    static MigratedItem withoutRunMarker(MigratedItem item) {
        return item.without(RUN_ID_ATTR).without(RUN_VERSION_ATTR).without(ORIGIN_ATTR);
    }

    /** 사본 행의 세 값만 담은 항목. 사본 행 조건과 비교에 쓴다. 회수 시각은 담지 않는다. */
    static MigratedItem copyCheckOf(MigratedItem status) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        for (String name : COPY_CHECK_ATTRS) {
            Object value = status.attribute(name);
            if (value != null) {
                attrs.put(name, value);
            }
        }
        return new MigratedItem(Table.ACCOUNT_STATUS, status.pk(), null, attrs);
    }

    /** 상태 항목이 사본 행 조건인가. 이관이 쓴 상태 항목은 실행 표식을 가진다. */
    static boolean isCopyCheck(MigratedItem item) {
        return item.table() == Table.ACCOUNT_STATUS && !item.has(RUN_ID_ATTR);
    }

    static boolean copyRowMatches(MigratedItem planned, MigratedItem copy) {
        return COPY_CHECK_ATTRS.stream().allMatch(a -> Objects.equals(planned.attribute(a), copy.attribute(a)));
    }

    static int indexOfProfile(List<MigratedItem> items) {
        for (int i = 0; i < items.size(); i++) {
            MigratedItem item = items.get(i);
            if (item.table() == Table.IDENTITY && "PROFILE".equals(item.sk()) && item.pk() != null && item.pk().startsWith(ACCT)) {
                return i;
            }
        }
        return -1;
    }

    /** 이 실행이 만든 출처. PROFILE 표식을 우선하고, 표식이 없으면 상태 행의 실행 표식으로 CREATED를 안다. 둘 다 없으면 null. */
    static String originOf(List<MigratedItem> group, String runId) {
        if (group == null) {
            return null;
        }
        boolean statusMarked = false;
        for (MigratedItem item : group) {
            if (item.table() == Table.ACCOUNT_STATUS && runId.equals(item.attribute(RUN_ID_ATTR))) {
                statusMarked = true;
            }
            if (item.table() == Table.IDENTITY && "PROFILE".equals(item.sk()) && runId.equals(item.attribute(RUN_ID_ATTR))) {
                Object origin = item.attribute(ORIGIN_ATTR);
                if (origin != null) {
                    return origin.toString();
                }
            }
        }
        return statusMarked ? ORIGIN_CREATED : null;
    }

    /**
     * 되돌리기 비교용 현재 묶음. 기대 묶음에 사본 행 조건이 있으면 현재 상태 행(표식 없음)은 세 값만 남긴다.
     * 사본 행의 회수 시각은 이관이 만든 것이 아니므로 비교·회수 판정에서 뺀다.
     */
    static List<MigratedItem> comparable(List<MigratedItem> current, List<MigratedItem> expected) {
        if (expected.stream().noneMatch(IdentityTransferRunner::isCopyCheck)) {
            return current;
        }
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : current) {
            out.add(isCopyCheck(item) ? copyCheckOf(item) : item);
        }
        return out;
    }

    private AccountResult copyRowLoad(UUID id, List<MigratedItem> planned, MigratedItem copy, int statusIndex,
                                             boolean sourceRevoked, Set<String> plannedKeys, Options options,
                                             String runId, List<MigratedItem> created) {
        if (sourceRevoked) {
            return new AccountResult(id, Outcome.REJECTED, List.of(REASON_REVOCATION_UNMAPPED));
        }
        if (!copyRowMatches(planned.get(statusIndex), copy)) {
            return new AccountResult(id, Outcome.MISMATCH, List.of(REASON_COPY_ROW_DIFFERS));
        }
        if (planned.size() > maxGroupItems) {
            return new AccountResult(id, Outcome.REJECTED, List.of(REASON_GROUP_TOO_LARGE));
        }
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < planned.size(); i++) {
            if (i != statusIndex) {
                keys.add(keyOf(planned.get(i)));
            }
        }
        if (new HashSet<>(keys).size() != keys.size() || keys.stream().anyMatch(plannedKeys::contains)) {
            return new AccountResult(id, Outcome.REJECTED, List.of(REASON_PLANNED_DUPLICATE));
        }
        if (!options.writeEnabled()) {
            plannedKeys.addAll(keys);
            return new AccountResult(id, Outcome.WOULD_WRITE, List.of());
        }
        List<MigratedItem> group = withRunMarker(planned, runId, ORIGIN_COPY);
        if (group == null) {
            return new AccountResult(id, Outcome.REJECTED, List.of("STATUS_VERSION_MISSING"));
        }
        List<MigratedItem> writes = new ArrayList<>(group);
        MigratedItem check = writes.remove(statusIndex);
        try {
            target.writeAllIfAbsent(writes, List.of(check));
        } catch (WriteConditionFailed e) {
            // 조건이 어긋나 아무것도 쓰지 않았다. 이 계정만 격리한다.
            return new AccountResult(id, Outcome.MISMATCH, List.of(REASON_COPY_ROW_CHANGED));
        } catch (RuntimeException e) {
            throw new TransferException("쓰기 결과를 확인하지 못했다. 재개하면 다시 비교한다");
        }
        plannedKeys.addAll(keys);
        created.addAll(group);
        return new AccountResult(id, Outcome.WRITTEN, List.of());
    }

    private static AccountResult copyRowAlreadyLoaded(UUID id, List<MigratedItem> planned,
                                                      List<Optional<MigratedItem>> current, int statusIndex) {
        boolean same = copyRowMatches(planned.get(statusIndex), current.get(statusIndex).get());
        for (int i = 0; same && i < planned.size(); i++) {
            if (i != statusIndex) {
                same = current.get(i).isPresent() && withoutRunMarker(current.get(i).get()).equals(planned.get(i));
            }
        }
        return new AccountResult(id, same ? Outcome.ALREADY_LOADED : Outcome.MISMATCH, List.of());
    }

    static boolean isRevocationMarked(MigratedItem item) {
        return item.has("revokedAfter") || item.has("mcpRevokedAfter") || REVOKED.equals(item.attribute("devAiAccess"))
                || startsWith(item.pk(), REVOKE_PENDING) || startsWith(item.sk(), REVOKE_PENDING);
    }

    static boolean isPendingFor(MigratedItem item, String accountId) {
        String prefix = REVOKE_PENDING + accountId;
        return startsWith(item.pk(), prefix) || startsWith(item.sk(), prefix);
    }

    /** 항목이 속한 계정 UUID. 상태 항목은 pk가 계정 UUID이고, 나머지는 ACCT# 키 또는 accountId 속성이다. */
    static String accountOf(MigratedItem item) {
        if (item.table() == Table.ACCOUNT_STATUS) {
            return item.pk();
        }
        if (item.pk() != null && item.pk().startsWith(ACCT)) {
            return item.pk().substring(ACCT.length());
        }
        // 세션 항목 pk = GSESS#<accountId> (DynamoTokenSessionAdapter). GSESS_TOKEN#은 이 접두어가 아니다.
        if (item.pk() != null && item.pk().startsWith("GSESS#")) {
            return item.pk().substring("GSESS#".length());
        }
        if (item.pk() != null && item.pk().startsWith("REVOKE_PENDING#")) {
            return item.pk().substring("REVOKE_PENDING#".length());
        }
        Object accountId = item.attribute("accountId");
        return accountId == null ? null : accountId.toString();
    }

    private static boolean sameItems(List<MigratedItem> current, List<MigratedItem> expected) {
        return current.size() == expected.size() && new HashSet<>(current).equals(new HashSet<>(expected));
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

    private static List<String> reasons(String first, List<String> rest) {
        List<String> out = new ArrayList<>();
        out.add(first);
        out.addAll(rest);
        return out;
    }

    static List<CredentialRow> credentialsOf(Snapshot page, UUID id) {
        return page.credentials().stream().filter(c -> c.accountId().equals(id)).toList();
    }

    static List<ExternalRow> externalsOf(Snapshot page, UUID id) {
        return page.externals().stream().filter(e -> e.accountId().equals(id)).toList();
    }

    /**
     * 외부 호출을 감싼다. 원인 예외는 붙이지 않는다. 메시지·스택·억제된 예외에 개인정보나 접속 문자열이 섞일 수 있어서다.
     * 진단 분류({@link #diagnosis})만 남긴다.
     */
    static <T> T guarded(String what, Supplier<T> call) {
        try {
            return call.get();
        } catch (TransferException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransferException(what + " 실패(" + diagnosis(e) + ")");
        }
    }

    /**
     * 진단용 분류만 돌려준다: 최상위 예외 클래스 이름, 원인 사슬의 저장소 오류 코드와 요청 ID, SQLState.
     * 예외 메시지, 원인 객체, 억제된 예외 값은 넣지 않는다. 원인 사슬은 깊이 8까지만 본다.
     */
    static String diagnosis(Throwable e) {
        StringBuilder out = new StringBuilder(e.getClass().getSimpleName());
        boolean aws = false;
        boolean sql = false;
        Throwable t = e;
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            if (!aws && t instanceof software.amazon.awssdk.awscore.exception.AwsServiceException svc) {
                aws = true;
                String code = svc.awsErrorDetails() == null ? null : svc.awsErrorDetails().errorCode();
                out.append(" code=").append(code).append(" requestId=").append(svc.requestId());
            }
            if (!sql && t instanceof java.sql.SQLException sqlEx) {
                sql = true;
                out.append(" SQLState=").append(sqlEx.getSQLState());
            }
        }
        return out.toString();
    }

    /** 적재 전 검사 결과. 건수와 사유 코드만 담는다. 계정 식별값은 없다. */
    public record PreloadCheckReport(boolean stagingChecked, long itemsInTarget, long stagingLeftover,
                                     long keylessItems, long runMarkerItems, long xferItems, long sourceAccounts,
                                     long sourceUnconvertible, long identityKeyOverlap, long sourceAccountItems,
                                     long sourceDuplicateKeys, long copyRowsCompared, long copyRowsMismatched,
                                     long targetOnlyAccounts, List<String> reasons) {
        public PreloadCheckReport {
            reasons = List.copyOf(reasons);
        }

        public boolean clear() {
            return reasons.isEmpty();
        }
    }

    /**
     * 점검 결과와 적재 전 사본 목록(다섯 값). 목록은 계정 번호를 담으므로 보고서와 분리해 두고 toString에 내용을 싣지 않는다.
     * 저장은 G-2에서 한다. 이 목록은 {@code rollbackAllRuns}의 적재 전 사본 입력으로 그대로 넣는다.
     */
    public record PreloadCheck(PreloadCheckReport report, List<MigratedItem> preloadCopies, boolean firstRun) {
        public PreloadCheck {
            preloadCopies = List.copyOf(preloadCopies);
        }

        @Override
        public String toString() {
            return "PreloadCheck[report=" + report + ", preloadCopies=" + preloadCopies.size()
                    + ", firstRun=" + firstRun + "]";
        }
    }

    /**
     * 적재 전 읽기 전용 검사(G-4). 쓰지 않는다. 두 테이블을 강한 일관성으로 끝까지 읽는다. 읽기 실패는 예외다.
     * 준비용 0건 검사는 kind가 STAGING이고 체크포인트가 없는 첫 실행에서만 한다. 합성 사본 행(테이블·키 기준)은 뺀다.
     * 실행 표식은 체크포인트의 실행 id 목록에 있으면 정상(이미 옮긴 항목)이고, 목록 밖이면 멈춘다.
     * 목록에 있는 표식의 항목은 겹침으로 보지 않는다.
     */
    public PreloadCheck preloadCheck(PreloadKind kind, List<MigratedItem> syntheticCopies) {
        Objects.requireNonNull(syntheticCopies, "syntheticCopies");
        Optional<Checkpoint> saved = guarded("체크포인트 읽기", checkpoints::load);
        Set<String> listed = new HashSet<>();
        if (saved.isPresent() && saved.get().runIds() != null) {
            listed.addAll(saved.get().runIds());
        }
        boolean stagingChecked = kind == PreloadKind.STAGING && saved.isEmpty();
        // 체크포인트가 없던 첫 실행에서 나온 목록만 되돌리기에 넘길 수 있다(rollbackAllRuns가 확인한다).
        boolean firstRun = saved.isEmpty();
        Set<String> copyKeys = new HashSet<>();
        Set<String> copyIds = new HashSet<>();
        for (MigratedItem copy : syntheticCopies) {
            copyKeys.add(itemKey(copy));
            String copyOwner = accountOf(copy);
            if (copyOwner != null) {
                copyIds.add(copyOwner);
            }
        }
        List<MigratedItem> all = guarded("전체 항목 읽기", target::scanAllItems);
        Map<String, MigratedItem> targetIdentity = new HashMap<>();
        Map<String, MigratedItem> targetStatus = new HashMap<>();
        // 표식은 프로필과 상태 행에만 붙는다. 같은 계정의 잠금·로그인·자격 행은 계정이 옮긴 계정이면 우리 것이다.
        Set<String> listedAccounts = new HashSet<>();
        for (MigratedItem item : all) {
            if (isListedRun(item, listed) && accountOf(item) != null) {
                listedAccounts.add(accountOf(item));
            }
        }
        long leftover = 0L;
        long keyless = 0L;
        long markers = 0L;
        long xfer = 0L;
        for (MigratedItem item : all) {
            if (stagingChecked && !copyKeys.contains(itemKey(item))) {
                leftover++;
            }
            if (accountOf(item) == null) {
                keyless++;
            }
            if (item.attribute(RUN_ID_ATTR) != null && !isListedRun(item, listed)) {
                markers++;
            }
            if (item.pk() != null && item.pk().startsWith("XFER#")) {
                xfer++;
            }
            if (item.table() == Table.IDENTITY) {
                targetIdentity.put(itemKey(item), item);
            } else if (item.table() == Table.ACCOUNT_STATUS && item.pk() != null) {
                targetStatus.put(item.pk(), item);
            }
        }

        // 원천을 끝까지 읽는다. 변환이 안 되는 계정은 막지 않고 건수로만 센다(기존 REJECTED 처리와 맞춘다).
        // 그 계정은 이관 실행에서 REJECTED가 되므로 완료로 나오지 않는다. 원천 총수와 어긋나면 SOURCE_INCOMPLETE로 막는다.
        Optional<SourceTotals> declaredStart = guarded("원천 총수 읽기", source::declaredTotals);
        long readCredentials = 0L;
        long readExternals = 0L;
        Set<String> sourceIds = new HashSet<>();
        Set<String> plannedIdentityKeys = new HashSet<>();
        List<MigratedItem> copies = new ArrayList<>();
        long sourceAccounts = 0L;
        long unconvertible = 0L;
        long overlap = 0L;
        long duplicates = 0L;
        long copyCompared = 0L;
        long copyMismatch = 0L;
        String cursor = "";
        while (true) {
            String from = cursor;
            Snapshot page = guarded("원천 읽기", () -> source.readPage(from, DEFAULT_PAGE_SIZE));
            validatePage(page, DEFAULT_PAGE_SIZE);
            if (page.accounts().isEmpty()) {
                break;
            }
            for (AccountRow account : page.accounts()) {
                String id = account.id().toString();
                if (id.compareTo(cursor) <= 0) {
                    throw new TransferException("원천 정렬 위반: 계정 순서가 커서보다 뒤가 아니다");
                }
                cursor = id;
                sourceAccounts++;
                sourceIds.add(id);
                Snapshot single = new Snapshot(List.of(account), credentialsOf(page, account.id()),
                        externalsOf(page, account.id()));
                readCredentials += single.credentials().size();
                readExternals += single.externals().size();
                SourceConversion converted = convertSource(single);
                if (!converted.conversion().issues().isEmpty() || !converted.verified()) {
                    unconvertible++;
                    // 변환이 안 된 계정의 사본 행도 목록 앞부분에 넣는다. 빠지면 되돌리기가 COPY_UNLISTED로 막는다.
                    MigratedItem unconvertedStatus = targetStatus.get(id);
                    if (unconvertedStatus != null && unconvertedStatus.attribute(RUN_ID_ATTR) == null) {
                        copies.add(fiveValueCopy(id, unconvertedStatus));
                    }
                    continue;
                }
                MigratedItem plannedStatus = null;
                for (MigratedItem planned : converted.conversion().items()) {
                    if (planned.table() == Table.ACCOUNT_STATUS) {
                        plannedStatus = planned;
                        continue;
                    }
                    String key = itemKey(planned);
                    if (!plannedIdentityKeys.add(key)) {
                        duplicates++;
                    }
                    MigratedItem existing = targetIdentity.get(key);
                    if (existing != null && !isOurs(existing, listed, listedAccounts)) {
                        overlap++;
                    }
                }
                MigratedItem tStatus = targetStatus.get(id);
                if (tStatus != null && tStatus.attribute(RUN_ID_ATTR) == null && plannedStatus != null) {
                    // 표식 없는 사본 행은 원천 계정의 사본이다. 세 값만 비교하고, 적재 전 목록에 다섯 값을 담는다.
                    copyCompared++;
                    if (!copyRowMatches(plannedStatus, tStatus)) {
                        copyMismatch++;
                    }
                    copies.add(fiveValueCopy(id, tStatus));
                }
            }
        }

        // 원천 계정 번호가 나오는 다른 identity 항목과, 대상에만 있는 계정.
        long sourceItems = 0L;
        for (MigratedItem item : all) {
            if (item.table() == Table.IDENTITY && !plannedIdentityKeys.contains(itemKey(item))
                    && !isOurs(item, listed, listedAccounts)) {
                String owner = accountOf(item);
                if (owner != null && sourceIds.contains(owner)) {
                    sourceItems++;
                }
            }
        }
        // 대상에만 있는 계정(상태 행만 있거나 identity 항목만 있는 계정)은 세기만 한다. 적재 전 목록에는 넣지 않는다.
        // 넣으면 되돌리기가 남의 계정이 바뀐 것을 막는 사유가 된다.
        Set<String> targetOnlyIds = new HashSet<>();
        for (MigratedItem item : all) {
            String owner = accountOf(item);
            if (owner != null && !sourceIds.contains(owner)) {
                targetOnlyIds.add(owner);
            }
        }
        long targetOnly = targetOnlyIds.size();
        Optional<SourceTotals> declaredEnd = guarded("원천 총수 읽기", source::declaredTotals);
        boolean sourceIncomplete = declaredStart.isEmpty() || !declaredStart.equals(declaredEnd)
                || declaredStart.get().accounts() != sourceAccounts
                || declaredStart.get().credentials() != readCredentials
                || declaredStart.get().externals() != readExternals;

        List<String> reasons = new ArrayList<>();
        if (stagingChecked && leftover > 0) {
            reasons.add("STAGING_NOT_EMPTY");
        }
        if (markers > 0) {
            reasons.add("RUN_MARKER_PRESENT");
        }
        if (xfer > 0) {
            reasons.add("XFER_ITEM_PRESENT");
        }
        if (overlap > 0) {
            reasons.add("IDENTITY_KEY_OVERLAP");
        }
        // 계약 3.18(MAJOR-1 (b)): 사본 목록의 계정이 원천 계정 집합에 없으면 거절한다(사본 행만 남은 계정이 목록에 들어가는 것을 막는다).
        if (copyIds.stream().anyMatch(id -> !sourceIds.contains(id))) {
            reasons.add("COPY_NOT_IN_SOURCE");
        }
        if (sourceItems > 0) {
            reasons.add("SOURCE_ACCOUNT_ITEM");
        }
        if (duplicates > 0) {
            reasons.add("SOURCE_DUPLICATE_KEY");
        }
        if (copyMismatch > 0) {
            reasons.add("COPY_ROW_MISMATCH");
        }
        if (sourceIncomplete) {
            reasons.add("SOURCE_INCOMPLETE");
        }
        PreloadCheckReport report = new PreloadCheckReport(stagingChecked, all.size(), leftover, keyless, markers,
                xfer, sourceAccounts, unconvertible, overlap, sourceItems, duplicates, copyCompared, copyMismatch,
                targetOnly, reasons);
        return new PreloadCheck(report, copies, firstRun);
    }

    private static boolean isOurs(MigratedItem item, Set<String> listed, Set<String> listedAccounts) {
        String owner = accountOf(item);
        return isListedRun(item, listed) || (owner != null && listedAccounts.contains(owner));
    }

    private static boolean isListedRun(MigratedItem item, Set<String> listed) {
        return item.attribute(RUN_ID_ATTR) instanceof String marker && listed.contains(marker);
    }

    /** 대상 상태 행에서 되돌리기가 보는 다섯 값만 뽑는다. 없는 값은 담지 않는다. */
    private static MigratedItem fiveValueCopy(String accountId, MigratedItem row) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        for (String name : COPY_JUDGE_ATTRS) {
            Object value = row.attribute(name);
            if (value != null) {
                attrs.put(name, value);
            }
        }
        return new MigratedItem(Table.ACCOUNT_STATUS, accountId, null, attrs);
    }

    private static String itemKey(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
    }

    /** 원천 한 계정의 변환 결과. verified는 이슈가 없고 검증도 통과했을 때만 참이다. */
    record SourceConversion(ConversionResult conversion, boolean verified) { }

    /** 원천 한 계정을 변환하고 검증한다. 되돌리기와 적재 전 점검이 같이 쓴다. */
    SourceConversion convertSource(Snapshot single) {
        ConversionResult conversion = converter.convert(single);
        boolean verified = conversion.issues().isEmpty() && verifier.verify(single, conversion).passed();
        return new SourceConversion(conversion, verified);
    }
}
