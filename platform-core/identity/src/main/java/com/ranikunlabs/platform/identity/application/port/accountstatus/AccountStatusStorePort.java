package com.ranikunlabs.platform.identity.application.port.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * YOU-CORE 계정 상태 저장소 포트(계약 §3.5·§3.10·§17.2.a, store=dynamodb 전용).
 *
 * <p>읽기는 ConsistentRead다. 조건부 쓰기는 조건이 맞지 않으면 {@link WriteResult#CONDITION_FAILED}를 돌려주고,
 * 저장소 장애는 {@link AccountStatusStoreException}으로 던진다. 판정 순서와 마커 계산은 호출 쪽
 * {@code AccountStatusCommandService}가 맡고, 이 포트는 한 번의 조건부 쓰기만 한다.
 *
 * <p>어떤 쓰기도 {@code ttl}을 쓰지 않는다. 감소하는 마커를 쓰지 않는다(호출 쪽 책임).
 */
public interface AccountStatusStorePort {

    enum WriteResult {
        COMMITTED,
        CONDITION_FAILED,
        /** 부여 Transact에서 회수 표식(REVOKE_PENDING#)이 미완료라서 막힌 경우. 계정 조건 실패와 구분한다. */
        PENDING_OPEN,
        /** 자격 값이 없는 계정의 운영자 회수에서 Dev AI 가입 기록(identity PROFILE)이 없어 막힌 경우. 다른 제품 계정이다. */
        NOT_DEV_AI_ACCOUNT
    }

    /** 자동 부여는 devAiAccess가 비어 있을 때만, 운영자 재부여는 REVOKED일 때만 허용한다. */
    enum GrantMode {
        AUTOMATIC,
        OPERATOR_REGRANT
    }

    /**
     * 상태 전이·회수와 같은 Transact로 남기는 감사 기록. 식별자는 어댑터가 무작위로 만든다.
     * actor·reason은 운영자 경로만 채운다(null이면 감사 항목에 쓰지 않는다). 계정 식별은 UUID만 쓰고 이메일은 넣지 않는다.
     */
    record Audit(String action, Instant at, String actor, String reason) {

        public Audit(String action, Instant at) {
            this(action, at, null, null);
        }
    }

    Optional<AccountStatusMirror> read(UUID accountId);

    /**
     * 차단 전이: accountStatus·version·두 마커를 한 항목 UpdateItem으로 쓰고, 감사 Put을 같은 Transact에 넣는다.
     * 마커 조건은 expected 값과 같아야 한다(absent는 attribute_not_exists).
     */
    WriteResult transition(
            UUID accountId,
            AccountStatusMirror expected,
            AccountStatus next,
            long newVersion,
            long newRevokedAfter,
            long newMcpRevokedAfter,
            Audit audit
    );

    /**
     * 운영자 상태 변경 한 번의 Transact(정지, 정지 해제, 탈퇴 처리): [0] 읽은 상태·version·마커가 그대로일 때만 상태 행을 한 번에 바꾼다,
     * [1] 감사 기록을 Put한다, [2] Dev AI 가입 기록이 있는지 확인한다. 없으면 {@link WriteResult#NOT_DEV_AI_ACCOUNT}이고 쓰지 않는다.
     *
     * <p>next가 ACTIVE면 마커를 바꾸지 않는다(정지 전 로그인과 연결이 되살아나지 않는다). SUSPENDED면 두 마커를 marker로 올린다.
     * WITHDRAWN이면 두 마커에 더해 devAiAccess=REVOKED와 withdrawnAt을 같은 갱신으로 쓴다. 이미 withdrawnAt이 있으면 쓰지 않는다.
     *
     * @param withdrawnAt next가 WITHDRAWN일 때 쓰는 탈퇴 시각(epoch 초). 그 밖에는 쓰지 않는다
     */
    WriteResult changeStatusByOperator(
            UUID accountId, AccountStatusMirror expected, AccountStatus next, long marker, long withdrawnAt, Audit audit);

    /** Dev AI 회수: devAiAccess=REVOKED, version, mcpRevokedAfter만 쓴다. accountStatus·revokedAfter는 건드리지 않는다. */
    WriteResult revokeDevAi(UUID accountId, AccountStatusMirror expected, long newVersion, long newMcpRevokedAfter);

    /**
     * 운영자 회수 한 번의 Transact: [0] 계정 항목을 devAiAccess가 읽은 값 그대로(GRANTED 또는 없음)이고 version = readVersion인
     * 조건에서 REVOKED로 바꾸고 mcpRevokedAfter를 올린다, [1] 같은 감사 기록을 Put한다. 두 쓰기는 함께 남거나 함께 실패한다.
     * 값이 없던 계정은 [2] Dev AI 가입 기록이 있어야 한다. 없으면 {@link WriteResult#NOT_DEV_AI_ACCOUNT}이고 쓰지 않는다.
     * 이미 REVOKED이면 조건 실패로 쓰지 않는다. 회수 미완료 표식은 보지 않는다(회수 우선).
     */
    WriteResult revokeDevAiByOperator(UUID accountId, AccountStatusMirror expected, long newVersion,
                                      long newMcpRevokedAfter, Audit audit);

    /**
     * Dev AI 부여(Transact). 계정 항목은 version = readVersion, accountStatus = ACTIVE 이고 mode에 맞는
     * devAiAccess 조건을 본다. REVOKE_PENDING#의 미완료 표식이 있으면 항목 조건 실패로 막는다.
     */
    WriteResult grantDevAi(UUID accountId, long readVersion, long newVersion, GrantMode mode);

    /** 미완료 회수 표식을 남긴다. 이미 있으면 그대로 둔다. 종결된 표식이면 다시 연다. 쓰기 실패는 예외다. */
    void markRevokePending(UUID accountId);

    /** 종결 결과. KEPT_OPEN은 계정이 그 사이 바뀌어 표식을 닫지 않았다는 뜻이다(안전 방향). */
    enum ResolveOutcome {
        RESOLVED,
        ALREADY_CLOSED,
        KEPT_OPEN
    }

    /**
     * 회수 표식을 종결한다. 계정 항목이 여전히 {@code devAiAccess = REVOKED}이고 {@code version = observedVersion}일
     * 때만 닫는다(한 Transact). 오래된 읽기로 다른 회수의 미완료 표식을 닫지 않게 하려는 조건이다.
     */
    ResolveOutcome resolveRevokePending(UUID accountId, long observedVersion);
}
