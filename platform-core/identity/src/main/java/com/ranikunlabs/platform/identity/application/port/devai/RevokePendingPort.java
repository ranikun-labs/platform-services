package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/**
 * 미완료 회수 표식(REVOKE_PENDING#) 조회 포트(store=dynamodb). 회수가 끝나지 않은 계정은 동의 확인 경로에서 거부한다.
 * 읽기 장애는 {@link com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException}이다.
 */
public interface RevokePendingPort {

    /** 미완료(resolvedAt 없음) 표식이 있으면 true. */
    boolean isOpen(UUID accountId);
}
