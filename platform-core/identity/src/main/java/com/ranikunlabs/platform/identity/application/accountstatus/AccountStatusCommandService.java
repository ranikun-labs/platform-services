package com.ranikunlabs.platform.identity.application.accountstatus;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.Audit;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.GrantMode;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.ResolveOutcome;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.IllegalAccountStatusTransitionException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatusRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * YOU-CORE 계정 상태 명령 서비스(계약 §3.5·§3.10, store=dynamodb 전용).
 *
 * <p>판정 순서는 이 클래스가 정한다. 읽기(ConsistentRead) → 허용 전이·표식 확인 → 단일 조건부 쓰기 순서다.
 * 쓰기가 조건 실패하면 다시 읽고 마커를 다시 계산해 상한({@link #MAX_CONDITION_ATTEMPTS})까지 재시도한다.
 *
 * <ul>
 *   <li>마커(revokedAfter·mcpRevokedAfter)는 {@code max(기존, now + O-2)}로만 쓴다. 감소하지 않는다.</li>
 *   <li>회수는 devAiAccess=REVOKED와 mcpRevokedAfter만 쓴다. 회수가 끝나지 않으면 REVOKE_PENDING을 남겨
 *       자동 부여를 막는다. 회수 우선이다.</li>
 *   <li>자동 부여는 재시도하지 않는다. 어떤 실패든 미부여(fail-closed)다.</li>
 * </ul>
 */
public class AccountStatusCommandService {

    /** 조건부 쓰기 재시도 상한. 기존 AccountStatusTransitionService와 같은 값(계약 T28). */
    public static final int MAX_CONDITION_ATTEMPTS = AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS;

    private static final Logger log = LoggerFactory.getLogger(AccountStatusCommandService.class);
    private static final String REVOKED = "REVOKED";
    private static final String GRANTED = "GRANTED";
    static final String OPERATOR_REVOKE_ACTION = "DEV_AI_REVOKE";
    static final int MAX_REASON_LENGTH = 200;

    /** 운영자 회수 결과. 조건 충돌 재시도는 서비스 안에서 끝나고, 저장소 장애만 예외로 나간다. */
    public enum OperatorRevokeResult {
        REVOKED,
        ALREADY_REVOKED,
        NOT_GRANTED,
        NOT_FOUND
    }

    /** 운영자 상태 변경 명령. 열어 둔 전이는 여기 적힌 것뿐이다. WITHDRAWN에서 나가는 전이는 없다(계약 §3.3, 부록 N.1). */
    public enum OperatorStatusCommand {
        SUSPEND(AccountStatus.SUSPENDED, EnumSet.of(AccountStatus.ACTIVE)),
        UNSUSPEND(AccountStatus.ACTIVE, EnumSet.of(AccountStatus.SUSPENDED)),
        /** 탈퇴 처리(부록 N.2 W2). 되돌릴 수 없다. 미인증(INACTIVE) 계정은 대상이 아니다(부록 N.3). */
        WITHDRAW(AccountStatus.WITHDRAWN, EnumSet.of(AccountStatus.ACTIVE, AccountStatus.SUSPENDED));

        private final AccountStatus next;
        private final Set<AccountStatus> from;

        OperatorStatusCommand(AccountStatus next, Set<AccountStatus> from) {
            this.next = next;
            this.from = from;
        }

        /** 이 상태에서 실행했을 때의 결과. 확인 모드와 실행이 같은 규칙을 쓴다. */
        public OperatorStatusResult judge(AccountStatus current) {
            if (current == next) {
                return OperatorStatusResult.ALREADY_DONE;
            }
            return from.contains(current) ? OperatorStatusResult.CHANGED : OperatorStatusResult.NOT_ALLOWED;
        }
    }

    public enum OperatorStatusResult {
        CHANGED,
        /** 이미 목표 상태다. 상태를 쓰지 않았고 감사도 남기지 않았다. */
        ALREADY_DONE,
        /** 지금 상태에서는 할 수 없는 변경이거나 Dev AI 가입 기록이 없는 계정이다. 쓰지 않았다. */
        NOT_ALLOWED,
        NOT_FOUND,
        /** 확인했던 version과 지금 version이 다르다. 쓰지 않았다. */
        VERSION_CHANGED
    }

    /** 운영자 재부여 결과. PENDING_REVOKE_OPEN은 미완료 회수 표식 때문에 거부됐다는 뜻이다. */
    public enum RegrantResult {
        REGRANTED,
        /** 대상이 아니거나(ACTIVE 아님, REVOKED 아님) 계정 조건이 그 사이 바뀌었다. */
        NOT_ELIGIBLE,
        PENDING_REVOKE_OPEN
    }

    public enum RevokeResult {
        /** 이번 호출에서 회수했다. */
        REVOKED,
        /** 이미 회수된 상태다. 쓰지 않았다. */
        NOOP,
        /** 회수가 끝나지 않았다. 미완료 표식을 남겼다(503 대상). */
        FAILED
    }

    private final AccountStatusStorePort store;
    private final Clock clock;
    private final long clockSkewSeconds;

    public AccountStatusCommandService(AccountStatusStorePort store, Clock clock, long clockSkewSeconds) {
        if (clockSkewSeconds < 0) {
            throw new IllegalArgumentException("clockSkewSeconds must not be negative");
        }
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
        this.clockSkewSeconds = clockSkewSeconds;
    }

    /**
     * ACTIVE 계정을 차단한다(ACTIVE -> SUSPENDED). 행이 없으면 만들지 않는다(차단할 ACTIVE 상태가 없다).
     *
     * @throws AccountStatusNotFoundException 행이 없을 때
     * @throws IllegalAccountStatusTransitionException 허용되지 않은 전이일 때
     * @throws AccountStatusMirrorConflictException 조건 재시도가 상한을 넘을 때(503)
     */
    public void block(UUID accountId) {
        Objects.requireNonNull(accountId);
        for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
            AccountStatusMirror stored = store.read(accountId).orElseThrow(AccountStatusNotFoundException::new);
            if (!AccountStatusRules.isAllowedTransition(stored.status(), AccountStatus.SUSPENDED)) {
                throw new IllegalAccountStatusTransitionException(stored.status(), AccountStatus.SUSPENDED);
            }
            long target = target();
            WriteResult result = store.transition(
                    accountId,
                    stored,
                    AccountStatus.SUSPENDED,
                    stored.version() + 1,
                    Math.max(orZero(stored.revokedAfter()), target),
                    Math.max(orZero(stored.mcpRevokedAfter()), target),
                    new Audit("BLOCK", clock.instant()));
            if (result == WriteResult.COMMITTED) {
                return;
            }
        }
        log.error("account-status block kept conflicting; attempts={} accountRef={}", MAX_CONDITION_ATTEMPTS, accountRef(accountId));
        throw new AccountStatusMirrorConflictException(MAX_CONDITION_ATTEMPTS);
    }

    /**
     * Dev AI 자격을 회수한다. 행이 없으면 미완료 표식을 남기고 실패로 끝낸다(행을 만들지 않는다).
     * 쓰기 조건이 상한까지 계속 실패하면 역시 표식을 남기고 실패로 끝낸다. 거짓 성공은 없다.
     */
    public RevokeResult revokeDevAi(UUID accountId) {
        Objects.requireNonNull(accountId);
        try {
            for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
                Optional<AccountStatusMirror> read = store.read(accountId);
                if (read.isEmpty()) {
                    markPendingOrAlarm(accountId);
                    return RevokeResult.FAILED;
                }
                AccountStatusMirror stored = read.get();
                if (REVOKED.equals(stored.devAiAccess())) {
                    // 읽은 버전(stored.version)에서만 닫는다. 그 사이 재부여·다른 회수가 있었으면 표식을 남긴다.
                    closePendingOrKeepOpen(accountId, stored.version());
                    return RevokeResult.NOOP;
                }
                long newMcpRevokedAfter = Math.max(orZero(stored.mcpRevokedAfter()), target());
                WriteResult result = store.revokeDevAi(accountId, stored, stored.version() + 1, newMcpRevokedAfter);
                if (result == WriteResult.COMMITTED) {
                    // 회수 자체는 성공이다. 표식 종결이 막히면 결과는 REVOKED로 두고 표식은 남긴다(안전 방향).
                    closePendingOrKeepOpen(accountId, stored.version() + 1);
                    return RevokeResult.REVOKED;
                }
            }
        } catch (AccountStatusStoreException storageFailure) {
            // 쓰기 결과를 모를 수 있다(타임아웃 등). 표식을 남기면 자동 부여는 막히고, 재실행은 NOOP으로 끝난다.
            markPendingOrAlarm(accountId);
            return RevokeResult.FAILED;
        }
        markPendingOrAlarm(accountId);
        return RevokeResult.FAILED;
    }

    /**
     * 운영자 회수 진입점(DynamoDB 저장소). CLI는 이 메서드만 부른다.
     *
     * <p>입력 검증은 부여 서비스와 같다. 운영자는 검증된 principal ARN이어야 하고, 사유는 1~200자이며 제어 문자·글자 방향 문자·@를 쓰지 않는다.
     * 검증은 저장소를 읽기 전에 한다. 계정을 읽은 뒤 GRANTED이거나 값이 없을 때 회수 Transact를 쓴다. 쓰기가 조건으로 실패하면 다시 읽고
     * 상한까지 재시도한다. 회수와 감사는 한 Transact라 함께 남거나 함께 실패한다.
     *
     * <ul>
     *   <li>{@link OperatorRevokeResult#REVOKED}: 이번 호출이 회수했다(감사 1건). 값이 없던 Dev AI 계정(이메일 인증 전 포함)도 해당하며,
     *       이후 인증해도 자격이 생기지 않는다.</li>
     *   <li>{@link OperatorRevokeResult#ALREADY_REVOKED}: 이미 회수된 상태다. 쓰지 않고 감사도 남기지 않는다(멱등).</li>
     *   <li>{@link OperatorRevokeResult#NOT_GRANTED}: 회수를 쓰지 않았다. 알 수 없는 값이거나, 값이 없고 Dev AI 가입 기록도 없는 다른 제품 계정이다.</li>
     *   <li>{@link OperatorRevokeResult#NOT_FOUND}: 계정 항목이 없다. 만들지 않는다.</li>
     * </ul>
     *
     * <p>저장소 장애는 예외로 보낸다. 쓰기 결과를 모를 수 있어도 같은 명령을 다시 실행하면 ALREADY_REVOKED로 끝난다.
     *
     * @throws IllegalArgumentException 운영자 ARN 형식 또는 사유가 맞지 않을 때(저장소를 읽기 전에 던진다)
     * @throws AccountStatusMirrorConflictException 조건 재시도가 상한을 넘을 때(503 대상)
     */
    public OperatorRevokeResult revokeDevAiByOperator(UUID accountId, String operator, String reason) {
        Objects.requireNonNull(accountId);
        if (!DevAiAccessService.isValidOperator(operator)) {
            throw new IllegalArgumentException("operator must be a verified principal ARN");
        }
        String checkedReason = checkReason(reason);
        for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
            Optional<AccountStatusMirror> read = store.read(accountId);
            if (read.isEmpty()) {
                return OperatorRevokeResult.NOT_FOUND;
            }
            AccountStatusMirror stored = read.get();
            if (REVOKED.equals(stored.devAiAccess())) {
                // 이전 회수가 남긴 미완료 표식을 관찰한 version에서 닫는다. 닫히지 않았으면(계정이 그 사이 바뀜) 다시 읽는다.
                if (resolveRevokePending(accountId, stored.version()) != ResolveOutcome.KEPT_OPEN) {
                    return OperatorRevokeResult.ALREADY_REVOKED;
                }
                continue;
            }
            if (stored.devAiAccess() != null && !GRANTED.equals(stored.devAiAccess())) {
                return OperatorRevokeResult.NOT_GRANTED;
            }
            long newMcpRevokedAfter = Math.max(orZero(stored.mcpRevokedAfter()), target());
            WriteResult result = store.revokeDevAiByOperator(accountId, stored, stored.version() + 1, newMcpRevokedAfter,
                    new Audit(OPERATOR_REVOKE_ACTION, clock.instant(), operator, checkedReason));
            if (result == WriteResult.COMMITTED) {
                // 회수는 이미 남았다. 종결이 막혀도 새 표식을 만들지 않는다. 기존 표식은 그대로 두고 재실행이 닫는다.
                closeAfterOperatorRevoke(accountId, stored.version() + 1);
                return OperatorRevokeResult.REVOKED;
            }
            if (result == WriteResult.NOT_DEV_AI_ACCOUNT) {
                return OperatorRevokeResult.NOT_GRANTED;
            }
            // 조건 실패는 부여·회수·버전 변화 중 하나다. 다시 읽어 판정한다.
        }
        log.error("dev AI operator revoke kept conflicting; attempts={} accountRef={}", MAX_CONDITION_ATTEMPTS, accountRef(accountId));
        throw new AccountStatusMirrorConflictException(MAX_CONDITION_ATTEMPTS);
    }

    /**
     * 운영자 상태 변경 진입점(정지, 정지 해제, 탈퇴 처리). 입력 검증과 재시도 규칙은 {@link #revokeDevAiByOperator}와 같다.
     *
     * <p>저장소 장애는 예외로 보낸다. 쓰기 결과를 모를 수 있어도 같은 명령을 다시 실행하면 ALREADY_DONE으로 끝난다.
     * 탈퇴 처리는 자격도 회수하므로, 열려 있던 회수 표식을 함께 닫는다. 다시 실행하면 남은 표식을 닫는다.
     *
     * @param expectedVersion 확인 모드에서 본 version. null이면 확인하지 않는다. 되돌릴 수 없는 WITHDRAW에는 반드시 필요하다
     * @throws IllegalArgumentException 운영자 ARN, 사유, version이 맞지 않을 때(저장소를 읽기 전에 던진다)
     * @throws AccountStatusMirrorConflictException 조건 재시도가 상한을 넘을 때(503 대상)
     */
    public OperatorStatusResult changeStatusByOperator(
            UUID accountId, OperatorStatusCommand command, String operator, String reason, Long expectedVersion) {
        return changeStatusByOperator(accountId, command, operator, reason, expectedVersion, null);
    }

    /**
     * 백업을 탈퇴 전 시점으로 복원한 계정에 탈퇴를 다시 적용할 때 쓰는 값(계약 부록 N.5의 4). 삭제 대장에서 옮긴다.
     *
     * @param ticket      삭제 접수 번호({@code DSR-YYYYMMDD-NNNN})
     * @param withdrawnAt 대장에 적힌 처음 탈퇴 시각
     */
    public record RestoredWithdrawal(String ticket, Instant withdrawnAt) {

        private static final java.util.regex.Pattern TICKET = java.util.regex.Pattern.compile("DSR-[0-9]{8}-[0-9]{4}");

        public RestoredWithdrawal {
            Objects.requireNonNull(withdrawnAt);
            if (ticket == null || !TICKET.matcher(ticket).matches()) {
                throw new IllegalArgumentException("ticket must be DSR-YYYYMMDD-NNNN");
            }
        }
    }

    /**
     * @param restored 복원된 계정에 처음 탈퇴 시각을 다시 적용할 때만 준다. WITHDRAW에서만 받고, 과거 시각이어야 한다. 두 마커는
     *                 평소처럼 지금 시각으로 올린다. 감사 기록의 시각도 지금이고 동작 이름과 사유에 복원 재적용임을 남긴다
     */
    public OperatorStatusResult changeStatusByOperator(UUID accountId, OperatorStatusCommand command, String operator,
                                                       String reason, Long expectedVersion, RestoredWithdrawal restored) {
        Objects.requireNonNull(accountId);
        if (restored != null && (command != OperatorStatusCommand.WITHDRAW || !restored.withdrawnAt().isBefore(clock.instant()))) {
            throw new IllegalArgumentException("a restored withdrawal needs WITHDRAW and a past time");
        }
        if (!DevAiAccessService.isValidOperator(operator)) {
            throw new IllegalArgumentException("operator must be a verified principal ARN");
        }
        if (command == OperatorStatusCommand.WITHDRAW && expectedVersion == null) {
            throw new IllegalArgumentException("withdraw needs the version seen in confirm mode");
        }
        String checkedReason = checkReason(reason);
        for (int attempt = 1; attempt <= MAX_CONDITION_ATTEMPTS; attempt++) {
            Optional<AccountStatusMirror> read = store.read(accountId);
            if (read.isEmpty()) {
                return OperatorStatusResult.NOT_FOUND;
            }
            AccountStatusMirror stored = read.get();
            OperatorStatusResult judged = command.judge(stored.status());
            if (judged == OperatorStatusResult.ALREADY_DONE && command == OperatorStatusCommand.WITHDRAW) {
                resolveRevokePending(accountId, stored.version());
            }
            if (judged != OperatorStatusResult.CHANGED) {
                return judged;
            }
            if (expectedVersion != null && expectedVersion != stored.version()) {
                return OperatorStatusResult.VERSION_CHANGED;
            }
            // 탈퇴 시각(감사 시각)과 폐기 시각은 같은 순간에서 계산한다. 따로 읽으면 초가 바뀔 때 탈퇴 시각이 더 늦을 수 있다.
            Instant now = clock.instant();
            WriteResult result = store.changeStatusByOperator(accountId, stored, command.next,
                    now.getEpochSecond() + clockSkewSeconds,
                    (restored == null ? now : restored.withdrawnAt()).getEpochSecond(),
                    restored == null ? new Audit("DEV_AI_" + command.name(), now, operator, checkedReason)
                            : new Audit("DEV_AI_WITHDRAW_RESTORED", now, operator,
                                    "복원 재적용 " + restored.ticket() + ": " + checkedReason));
            if (result == WriteResult.COMMITTED) {
                if (command == OperatorStatusCommand.WITHDRAW) {
                    closeAfterOperatorRevoke(accountId, stored.version() + 1);
                }
                return OperatorStatusResult.CHANGED;
            }
            if (result == WriteResult.NOT_DEV_AI_ACCOUNT) {
                return OperatorStatusResult.NOT_ALLOWED;
            }
        }
        log.error("account-status operator change kept conflicting; command={} attempts={} accountRef={}",
                command, MAX_CONDITION_ATTEMPTS, accountRef(accountId));
        throw new AccountStatusMirrorConflictException(MAX_CONDITION_ATTEMPTS);
    }

    private ResolveOutcome resolveRevokePending(UUID accountId, long observedVersion) {
        // 저장소 장애는 그대로 던진다. 같은 명령을 다시 실행하면 이 경로에서 다시 닫는다.
        return store.resolveRevokePending(accountId, observedVersion);
    }

    /**
     * 사유 검사. 한 줄에 한 사실만 남도록 줄바꿈·글자 방향 제어 문자를 막고, 개인 식별 가능한 이메일 기호 {@code @}를 막는다.
     */
    public static String checkReason(String reason) {
        if (reason == null) {
            throw new IllegalArgumentException("reason is required");
        }
        // strip() 전에 원문을 본다. 문단 구분자(U+2029)처럼 공백으로 분류되는 문자가 끝에서 지워져 빠지지 않게 한다.
        if (reason.indexOf('@') >= 0) {
            throw new IllegalArgumentException("reason must not contain '@'");
        }
        if (reason.chars().anyMatch(AccountStatusCommandService::isForbiddenReasonCharacter)) {
            throw new IllegalArgumentException("reason must not contain control or bidirectional formatting characters");
        }
        String trimmed = reason.strip();
        if (trimmed.isEmpty() || trimmed.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("reason must be 1-" + MAX_REASON_LENGTH + " characters");
        }
        return trimmed;
    }

    /** ISO 제어 문자, 줄·문단 구분자(U+2028·U+2029), 글자 방향 제어(U+202A~U+202E, U+2066~U+2069)를 막는다. */
    private static boolean isForbiddenReasonCharacter(int codePoint) {
        return Character.isISOControl(codePoint)
                || codePoint == 0x2028 || codePoint == 0x2029
                || (codePoint >= 0x202A && codePoint <= 0x202E)
                || (codePoint >= 0x2066 && codePoint <= 0x2069);
    }

    /**
     * 가입·인증 직후 자동 부여. 저장소 장애나 조건 실패는 모두 미부여(false)다. 재시도하지 않는다.
     * 호출자는 결과와 무관하게 인증 응답을 성공으로 돌려준다(계약 §3.10 보충).
     */
    public boolean grantDevAiAutomatically(UUID accountId) {
        Objects.requireNonNull(accountId);
        try {
            Optional<AccountStatusMirror> read = store.read(accountId);
            if (read.isEmpty()) {
                return false;
            }
            AccountStatusMirror stored = read.get();
            if (stored.status() != AccountStatus.ACTIVE || stored.devAiAccess() != null) {
                // REVOKED는 자동으로 되살리지 않는다. 이미 GRANTED여도 다시 쓰지 않는다.
                return false;
            }
            return store.grantDevAi(accountId, stored.version(), stored.version() + 1, GrantMode.AUTOMATIC)
                    == WriteResult.COMMITTED;
        } catch (AccountStatusStoreException storageFailure) {
            log.error("dev AI automatic grant failed closed; accountRef={}", accountRef(accountId));
            return false;
        }
    }

    /**
     * 운영자 재부여. REVOKED이고 ACTIVE인 계정만 대상이다. 마커는 바꾸지 않는다.
     *
     * @return 부여했으면 true. 대상이 아니거나 조건이 맞지 않으면 false
     */
    public RegrantResult regrantDevAi(UUID accountId) {
        Objects.requireNonNull(accountId);
        AccountStatusMirror stored = store.read(accountId).orElseThrow(AccountStatusNotFoundException::new);
        if (stored.status() != AccountStatus.ACTIVE || !REVOKED.equals(stored.devAiAccess())) {
            return RegrantResult.NOT_ELIGIBLE;
        }
        WriteResult result = store.grantDevAi(accountId, stored.version(), stored.version() + 1, GrantMode.OPERATOR_REGRANT);
        if (result == WriteResult.COMMITTED) {
            return RegrantResult.REGRANTED;
        }
        if (result == WriteResult.PENDING_OPEN) {
            log.warn("dev AI regrant refused: revoke pending mark is open; run revoke again to close it, then regrant. accountRef={}",
                    accountRef(accountId));
            return RegrantResult.PENDING_REVOKE_OPEN;
        }
        return RegrantResult.NOT_ELIGIBLE;
    }

    /**
     * 관찰한 버전에서만 표식을 닫는다. 닫지 못하면(계정이 바뀌었거나 저장소 장애) 표식을 남긴다.
     * 이 함수는 회수 결과(REVOKED·NOOP)를 바꾸지 않는다. 판정은 회수 쓰기 자체로 끝난다.
     */
    private void closePendingOrKeepOpen(UUID accountId, long observedVersion) {
        try {
            if (store.resolveRevokePending(accountId, observedVersion)
                    == ResolveOutcome.KEPT_OPEN) {
                log.warn("dev AI revoke pending kept open: account changed after the observed version; accountRef={}",
                        accountRef(accountId));
            }
        } catch (AccountStatusStoreException resolveFailure) {
            log.error("dev AI revoke pending resolve failed; pending is kept open; accountRef={}", accountRef(accountId));
            markPendingOrAlarm(accountId);
        }
    }

    /**
     * 운영자 회수 뒤의 표식 종결. 저장소 장애면 경보만 남기고 표식을 새로 만들지 않는다. 새 표식은 재부여를 막는다.
     * 기존 표식은 열린 채 남고, 같은 명령을 다시 실행하면 ALREADY_REVOKED 경로가 관찰한 version으로 닫는다.
     */
    private void closeAfterOperatorRevoke(UUID accountId, long committedVersion) {
        try {
            if (store.resolveRevokePending(accountId, committedVersion) == ResolveOutcome.KEPT_OPEN) {
                log.warn("dev AI operator revoke: pending kept open after the commit; rerun closes it; accountRef={}",
                        accountRef(accountId));
            }
        } catch (AccountStatusStoreException resolveFailure) {
            log.error("dev AI operator revoke committed but pending close failed; no new mark written; rerun closes it; accountRef={}",
                    accountRef(accountId));
        }
    }

    private void markPendingOrAlarm(UUID accountId) {
        try {
            store.markRevokePending(accountId);
        } catch (AccountStatusStoreException markFailure) {
            // 알려진 한계: 표식 쓰기 자체가 실패하면 자동 부여를 막을 근거가 없다. 경보로 남기고 FAILED로 끝낸다.
            log.error("dev AI revoke pending mark failed; manual review required; accountRef={}", accountRef(accountId));
        }
    }

    /** 로그용 계정 참조. 감사 어댑터(Slf4jDevAiAuditAdapter.accountRef)와 같은 방식이다(UUID 소문자 SHA-256 앞 32자리). */
    public static String accountRef(UUID accountId) {
        String canonical = accountId.toString().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private long target() {
        return clock.instant().getEpochSecond() + clockSkewSeconds;
    }

    private static long orZero(Long value) {
        return value == null ? 0L : value;
    }
}
