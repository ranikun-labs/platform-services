package com.ranikunlabs.platform.foundation.outbox;

/**
 * 이벤트 상태. 전이는 {@code PENDING → LEASED → PUBLISHED}가 정상 경로다.
 * 실패하면 {@code LEASED → RETRY_WAIT → (claim) LEASED}를 돌고, 시도 한도에 닿으면 {@code DEAD}로 끝난다.
 * {@code PUBLISHED}와 {@code DEAD}는 릴레이가 다시 집지 않는다.
 */
public enum OutboxStatus {
    PENDING,
    LEASED,
    RETRY_WAIT,
    PUBLISHED,
    DEAD
}
