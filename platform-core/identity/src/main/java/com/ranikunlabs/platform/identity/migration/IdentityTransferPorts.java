package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * RPL-601 이관 실행 틀의 포트(경계 인터페이스)다. 실제 PostgreSQL·DynamoDB·저장소 구현은 여기에 없다(Owner Gate).
 * 시험용 메모리 구현은 test 소스에 둔다. 이 패키지는 스프링 빈으로 등록하지 않는다.
 */
public final class IdentityTransferPorts {

    private IdentityTransferPorts() {
    }

    /**
     * 원천 읽기 전용 포트. 계정 UUID 문자열 순서로 {@code afterAccountId}보다 큰 계정을 최대 {@code limit}개 준다.
     *
     * <p>계약: 페이지에 든 계정의 자격 증명과 외부 계정 행은 전부 같은 페이지에 있어야 한다. 소속 계정이 페이지에 없는
     * 행이 있으면 실행기는 중단한다. 빈 페이지는 원천의 끝일 때만 준다.
     */
    public interface Source {
        /**
         * 원천 식별값. 체크포인트에 저장되고 재개 때 비교된다. 주소 원문·사용자 이름·비밀번호를 담지 않는다.
         * 기본값은 빈 값이다. 쓰기 실행은 빈 식별값을 거절하므로 쓰기를 하는 구현체는 반드시 재정의한다.
         */
        default String sourceIdentity() {
            return "";
        }

        Snapshot readPage(String afterAccountId, int limit);

        /**
         * 원천이 알려 준 총수(계정·자격 증명·외부 계정 행 수). 알 수 없으면 empty다. 실행기는 empty를 완료로 보지 않는다
         * (fail-closed). 실행 전후 두 번 읽어 같은지 비교해 실행 도중 원천이 바뀌었는지 본다.
         */
        default Optional<SourceTotals> declaredTotals() {
            return Optional.empty();
        }
    }

    /** 원천 총수. 종류별 행 수다. 음수는 허용하지 않는다. */
    public record SourceTotals(long accounts, long credentials, long externals) {
        public SourceTotals {
            if (accounts < 0 || credentials < 0 || externals < 0) {
                throw new IllegalArgumentException("source totals must not be negative");
            }
        }
    }

    /**
     * 대상 읽기 전용 포트. 전체 재비교(IdentityFullRecheck)는 이 타입만 받아 쓰기·삭제 호출이 구조적으로 불가능하다.
     */
    public interface TargetReader {
        Optional<MigratedItem> get(Table table, String pk, String sk);

        /**
         * 두 테이블을 끝까지 한 번씩 읽어 계정 UUID별 묶음을 돌려준다. 계정이 여럿이면 계정마다 조회하지 말고 이것을 한 번 쓴다.
         * 계정 소속 항목 전부(묶음의 완전성 계약). 계약: 키 종류와 무관하게 이 계정 것으로 판정되는 모든 항목을 돌려준다.
         * 상태 항목은 실행 표식(xferRunId, xferWrittenVersion)을 포함한 모든 속성을 그대로 돌려준다.
         * 표식이 없으면 되돌리기는 그 계정을 건너뛴다(방어선. 실제 런타임 변경은 UpdateItem이라 표식을 남긴다).
         * 상태 항목(pk가 계정 UUID), ACCT# 키 항목(프로필·비밀번호 자격 증명·외부 계정 역참조),
         * 이메일 잠금 항목(pk가 EMAIL#&lt;HMAC&gt;, accountId 속성), LOGIN#&lt;로그인 ID&gt; 항목(accountId 속성),
         * accountId 속성을 가진 외부 계정 행(pk가 EXT#…), REVOKE_PENDING#&lt;계정 UUID&gt; 항목을 포함한다.
         * 외부 계정 행을 찾지 못하는 구현은 되돌리기를 적용하면 안 된다.
         * 계약: 키와 문자열 속성 어디에든 계정 UUID가 나오는 항목을 그 계정 묶음에 넣는다(EXT#·RT#처럼 키에 UUID가 없는 항목 포함).
         * 조회가 중간에 끊기면 예외다. 일부만 읽은 결과를 완전한 묶음처럼 돌려주면 안 된다.
         */
        Map<String, List<MigratedItem>> scanAccountGroups();

        /**
         * 두 테이블의 모든 항목을 끝까지 읽는다. 계정 번호가 없는 항목도 포함한다(준비용 0건 검사용).
         * 구현하지 않은 대상은 거절한다. 빈 목록을 돌려주면 검사가 거짓으로 통과하기 때문이다.
         */
        default List<MigratedItem> scanAllItems() {
            throw new UnsupportedOperationException("이 대상은 전체 항목 읽기를 지원하지 않는다");
        }

        /**
         * 대상에 항목이 있는 계정 UUID 문자열 전부(상태 항목과 ACCT# 항목 기준). 전체 재비교가 대상에만 있는 계정을 찾을 때 쓴다.
         * 계약: 조회가 중간에 끊기거나 일부만 읽었으면 예외를 던진다. 일부 결과를 완전한 목록처럼 돌려주면 안 된다.
         */
        Set<String> listAccountIds();
    }

    /**
     * 대상 저장 포트. 쓰기·삭제 메서드는 실행기가 쓰기 모드이고 되돌리기를 적용할 때만 호출한다(dry-run은 조회만 한다).
     */
    public interface Target extends TargetReader {
        /** 대상 식별값(표 이름과 리전). 체크포인트에 저장되고 재개 때 비교된다. 비어 있으면 쓰기 실행을 거절한다. */
        String targetIdentity();

        /**
         * 묶음 전체를 원자적으로 쓴다. 항목 하나라도 이미 있거나 쓰기가 실패하면 아무것도 쓰지 않고 예외를 던진다.
         * 예외가 나도 실제로는 써졌을 수 있다(응답 유실). 실행기는 이를 확정 실패로 보지 않고 재개 때 다시 비교한다.
         */
        default void writeAllIfAbsent(List<MigratedItem> items) {
            writeAllIfAbsent(items, List.of());
        }

        /**
         * 묶음을 원자적으로 쓴다. {@code copyChecks}는 쓰지 않고 현재 값만 확인하는 조건이다(RPL-565 G-9).
         * 사본 행({@code ACCOUNT_STATUS})의 세 값(version, accountStatus, devAiAccess)이 목록과 같을 때만 쓴다.
         * 조건이 하나라도 어긋나면 아무것도 쓰지 않고 {@link WriteConditionFailed}를 던진다.
         * 권한: 운영 구현은 조건 검사에 {@code dynamodb:ConditionCheckItem}이 필요하다(계약 3.6).
         */
        void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks);

        /**
         * 원자적으로: {@code expected}가 모두 현재 값과 같고, 계정 소속 항목이 {@code expected}와 정확히 같고,
         * 회수 표식(REVOKE_PENDING#&lt;계정 UUID&gt; 포함)이 없을 때만 전부 지운다. 조건이 하나라도 어긋나면 아무것도 지우지 않고 false다.
         * 상태 항목은 {@code expected}에 없는 회수 관련 속성(revokedAfter, mcpRevokedAfter, devAiAccess, withdrawnAt)이 없어야 한다.
         * 이 조건은 조회와 삭제 사이에 속성이 추가되는 경우를 막는다. 새 항목이 생기는 경우는 조건으로 막을 수 없다(고아·신규 행).
         * 그래서 실제 이관 전에 쓰기 동결이 필요하다(계약 문서 F7).
         * 운영 구현은 identity-transfer-tool 모듈의 DynamoIdentityTransferTarget에 있고, 같은 조건식과 DynamoDB Local 계약 시험을 통과해야 한다(N2).
         */
        boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected);
    }

    /**
     * 체크포인트. 마지막 처리 계정 UUID, 처리 개수, 도구 버전, 결과 종류별 누적 개수만 담는다.
     */
    public record Checkpoint(String lastAccountId, long processed, String toolVersion, Map<String, Long> counts,
                             String sourceId, String targetId, List<String> runIds) {
        public Checkpoint {
            counts = Map.copyOf(counts);
            runIds = runIds == null ? null : List.copyOf(runIds);
        }

        /** 옛 형식: 원천·대상 식별값과 실행 ID 목록이 없다. 재개 때 거절된다. */
        public Checkpoint(String lastAccountId, long processed, String toolVersion, Map<String, Long> counts) {
            this(lastAccountId, processed, toolVersion, counts, null, null, null);
        }

        @Override
        public String toString() {
            return "Checkpoint[processed=" + processed + ", toolVersion=" + toolVersion + ", counts=" + counts
                    + ", runs=" + (runIds == null ? "none" : runIds.size()) + "]";
        }
    }

    public interface CheckpointStore {
        Optional<Checkpoint> load();

        void save(Checkpoint checkpoint);

        /** 되돌리기 뒤 호출한다. 대상이 체크포인트 가정과 달라졌으므로 다음 실행은 처음부터 다시 비교한다. */
        void clear();
    }

    /**
     * 실행 기록과 적재 전 목록까지 저장하는 저장소(G-2). 체크포인트 저장을 포함한다. 쓰기 실행은 이 저장소 없이 시작하지 않는다.
     * {@link #beginRun}은 첫 쓰기 전에 성공해야 하고, 실패하면 대상에 아무것도 쓰지 않는다.
     * 잠금은 {@link #endRun}이나 {@link #releaseRunLock}으로만 풀린다. 자동 만료는 없다.
     */
    public interface RunStore extends CheckpointStore {
        /**
         * 실행 하나의 저장 정보. 실행 id가 없으면 {@link #runInfo}가 null을 준다.
         * {@code firstRunId}는 이 실행이 속한 이관의 첫 실행 id다. {@code copies}와 {@code listComplete}는 이 실행의 적재 전 목록이다.
         * {@code rollbackGroup}은 함께 되돌린 실행 id 집합(정렬 후 쉼표로 이은 값)이고, 되돌린 적이 없으면 null이다.
         */
        record RunInfo(boolean firstRun, String firstRunId, List<MigratedItem> copies, boolean listComplete,
                       String rollbackGroup) {
        }

        /** 되돌리기 판정. {@code refusal}이 null이면 {@code copies}(첫 실행 목록)를 쓸 수 있다. 아니면 사유 코드다. */
        record FirstRunLookup(String refusal, List<MigratedItem> copies, String rollbackGroup) {
        }

        /** 실행 id 하나의 저장 정보. 없으면 null이다. */
        RunInfo runInfo(String runId);

        /** 색인에 기록된 모든 실행 id(정렬 안 됨). 체크포인트를 비운 뒤에도 남는다. */
        List<String> indexedRunIds();

        /** 쓰기 실행 또는 되돌리기가 잠금을 잡는다. 이미 잡혀 있으면 거절한다. 자동 만료는 없다. */
        void acquireRunLock(String owner);

        /** 쓰기 시작 전: 적재 전 목록, 실행 기록, 색인을 저장한다. 잠금은 호출자가 이미 잡고 있다. */
        void beginRun(String runId, boolean firstRun, String firstRunId, List<MigratedItem> preloadCopies);

        /** 정상 종료: 실행 기록에 종료 시각과 결과를 남기고 잠금을 푼다. */
        void endRun(String runId, Map<String, Long> runCounts);

        /** 소유자가 일치할 때만 잠금을 푼다. 실행 중 예외나 되돌리기 종료에서 호출한다. */
        void releaseRunLock(String owner);

        /** 잡힌 잠금의 소유자, 종류(TRANSFER 또는 ROLLBACK), 잡은 시각(UTC ISO). 잠금이 없으면 null. */
        record LockInfo(String owner, String kind, String acquiredAt) {
        }

        default LockInfo lockHolder() {
            return null;
        }

        /**
         * 되돌리기 판정. 실행 id 집합이 저장된 첫 실행 목록을 쓸 수 있는지 정한다.
         * 사유 코드: UNKNOWN_RUN_ID, TWO_FIRST_RUNS, MIXED_MIGRATIONS, NO_FIRST_RUN, LIST_INCOMPLETE,
         * PARTIAL_SET(되돌린 집합의 일부), MIXED_SET(되돌린 것과 아닌 것이 섞임).
         */
        default FirstRunLookup lookupFirstRun(List<String> runIds) {
            return decide(runIds, this::runInfo);
        }

        /** 함께 되돌린 실행 집합을 표시하고 되돌리기 결과 건수를 남긴다. 같은 집합으로 다시 표시해도 같은 결과다. */
        void markRolledBack(List<String> runIds, Map<String, Long> rollbackCounts);

        /** 끝까지 읽었음을 끝 위치 초기화 저장 전에 표시한다. */
        void markReachedEnd(String runId);

        boolean reachedEnd(String runId);

        /** 판정 규칙의 한 곳. 저장소 구현은 실행 정보만 주고, 판정은 이 메서드가 한다. */
        static FirstRunLookup decide(List<String> runIds, java.util.function.Function<String, RunInfo> infoOf) {
            if (runIds == null || runIds.isEmpty()) {
                return new FirstRunLookup("EMPTY_SET", null, null);
            }
            java.util.Map<String, RunInfo> infos = new java.util.LinkedHashMap<>();
            for (String id : runIds) {
                RunInfo info = id == null ? null : infoOf.apply(id);
                if (info == null) {
                    return new FirstRunLookup("UNKNOWN_RUN_ID", null, null);
                }
                infos.put(id, info);
            }
            if (infos.values().stream().filter(RunInfo::firstRun).count() > 1) {
                return new FirstRunLookup("TWO_FIRST_RUNS", null, null);
            }
            java.util.Set<String> firstIds = new java.util.HashSet<>();
            for (RunInfo info : infos.values()) {
                firstIds.add(info.firstRunId());
            }
            if (firstIds.size() != 1) {
                return new FirstRunLookup("MIXED_MIGRATIONS", null, null);
            }
            String firstId = firstIds.iterator().next();
            RunInfo first = infos.containsKey(firstId) ? infos.get(firstId) : infoOf.apply(firstId);
            if (first == null) {
                return new FirstRunLookup("UNKNOWN_RUN_ID", null, null);
            }
            if (!first.firstRun()) {
                return new FirstRunLookup("NO_FIRST_RUN", null, null);
            }
            if (!first.listComplete()) {
                return new FirstRunLookup("LIST_INCOMPLETE", null, null);
            }
            java.util.List<String> rolled = new java.util.ArrayList<>();
            java.util.Set<String> groups = new java.util.HashSet<>();
            for (java.util.Map.Entry<String, RunInfo> e : infos.entrySet()) {
                if (e.getValue().rollbackGroup() != null) {
                    rolled.add(e.getKey());
                    groups.add(e.getValue().rollbackGroup());
                }
            }
            if (rolled.isEmpty()) {
                return new FirstRunLookup(null, first.copies(), null);
            }
            if (groups.size() != 1) {
                return new FirstRunLookup("MIXED_SET", null, null);
            }
            // 표시는 삭제가 끝난 뒤에만 쓴다. 그래서 같은 묶음의 표시가 일부만 남아도 되돌리기는 끝난 것이다.
            // 같은 집합으로 다시 실행하면 나머지 표시를 채운다(설계 G-1). 표시가 하나도 없는 실행은 위의 첫 분기에서 처리한다.
            String group = groups.iterator().next();
            java.util.Set<String> groupIds = new java.util.HashSet<>(java.util.Arrays.asList(group.split(",")));
            if (groupIds.equals(new java.util.HashSet<>(infos.keySet()))) {
                return new FirstRunLookup(null, first.copies(), group);
            }
            return new FirstRunLookup(groupIds.containsAll(infos.keySet()) ? "PARTIAL_SET" : "MIXED_SET", null, null);
        }
    }

    /** 사본 행 조건(또는 항목 부재 조건)이 어긋나 아무것도 쓰지 않았다. 실행기는 그 계정만 격리한다. */
    public static final class WriteConditionFailed extends RuntimeException {
        public WriteConditionFailed(String message) {
            super(message);
        }
    }

    /** 실행 중단 예외. 메시지에는 고정 문구·검증 코드 이름·예외 클래스 이름만 담고(계정 UUID는 담지 않는다), 원인 예외는 연결하지 않는다. */
    public static class TransferException extends RuntimeException {
        public TransferException(String message) {
            super(message);
        }
    }

    /** 쓰기 전에 낸 거절. 고정 사유 코드를 담는다(운영 명령은 쓰기가 없었을 때만 종료 2로 알린다). */
    public static final class RefusalBeforeWrite extends TransferException {
        private final String code;

        public RefusalBeforeWrite(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** 되돌리기 판정·목록 거절. 쓰기 전에 나며 삭제는 0건이다. 고정 사유 코드를 담는다. */
    public static final class RollbackRefusal extends IllegalArgumentException {
        private final String code;

        public RollbackRefusal(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /**
     * 되돌리기는 끝났지만 잠금 해제만 실패했다. 결과를 잃지 않도록 결과 객체와 잠금 소유자를 담는다(N2).
     * 호출자는 결과를 그대로 보고하고, 잠금이 남았다는 사실과 소유자를 함께 알린다.
     */
    public static final class RollbackCompletedUnlockFailed extends TransferException {
        private final String owner;
        private final transient Object result;

        /** 해제 뒤 잠금 행에 남은 소유자가 이 되돌리기의 소유자다. */
        public static final String MINE = "MINE";
        /** 해제 뒤 잠금 상태를 읽지 못했다. 잠금이 있는지 없는지 모른다. */
        public static final String UNKNOWN = "UNKNOWN";
        private final String state;

        public RollbackCompletedUnlockFailed(String owner, Object result) {
            this(owner, result, MINE);
        }

        public RollbackCompletedUnlockFailed(String owner, Object result, String state) {
            super("되돌리기는 끝났지만 잠금 해제에 실패했다(잠금 소유자 " + owner + ", 상태 " + state
                    + "). 운영자가 잠금을 확인한 뒤 명시 해제해야 다음 쓰기와 되돌리기가 진행된다");
            this.owner = owner;
            this.result = result;
            this.state = state;
        }

        /** {@link #MINE} 또는 {@link #UNKNOWN}. */
        public String state() {
            return state;
        }

        public String owner() {
            return owner;
        }

        /** 완료된 되돌리기 결과(WholeRollbackReport 또는 RecoveryReport). */
        public Object result() {
            return result;
        }
    }
}
