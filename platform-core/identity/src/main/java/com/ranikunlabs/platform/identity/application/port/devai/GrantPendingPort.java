package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/**
 * 부여 대기 표식 {@code GRANT_PENDING#<accountId>}(DEC-160·DEC-166). Dev AI 이메일 인증 완료 과정만 만든다.
 * Delete는 없고 미완료 = resolvedAt 없음이다. 표식이 없으면 어떤 재부여도 하지 않는다(fail-closed).
 */
public interface GrantPendingPort {

    /** 미완료 표식이 있으면 true. 저장소 장애는 AccountStatusStoreException이다. */
    boolean isPending(UUID accountId);

    /** 표식을 종결한다(resolvedAt 기록). 이미 종결됐거나 없으면 아무것도 쓰지 않는다. */
    void resolve(UUID accountId);
}
