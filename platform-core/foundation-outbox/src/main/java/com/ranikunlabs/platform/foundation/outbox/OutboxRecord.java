package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;

/**
 * 저장소에 있는 이벤트의 현재 상태. 진단·시험용 읽기 모델이며 릴레이 판단은 claim 조건으로만 한다.
 *
 * @param dueAt PENDING·RETRY_WAIT는 다음에 집을 수 있는 시각, LEASED는 임대 만료 시각, DEAD는 DEAD가 된 시각(DEAD 목록의 정렬 기준).
 *              PUBLISHED는 비어 있다.
 * @param owner 마지막으로 집은 릴레이 식별자. 발행 완료 뒤에도 남는다.
 */
public record OutboxRecord(
        OutboxEvent event,
        OutboxStatus status,
        int attempt,
        long fence,
        Instant dueAt,
        Instant publishedAt,
        String owner,
        String lastError) {
}
