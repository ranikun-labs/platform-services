package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;

/**
 * 릴레이가 claim으로 얻은 임대. 이후 발행 완료·실패 기록은 {@code fence}가 일치할 때만 받아들여진다.
 *
 * @param fence 이 임대의 세대 번호. 같은 이벤트를 다시 집을 때마다 1씩 오른다. 낡은 임대는 이 값으로 걸러진다.
 * @param attempt 이번 claim을 포함한 시도 횟수
 * @param leaseUntil 임대 만료 시각. 지나면 다른 릴레이가 다시 집을 수 있다.
 */
public record ClaimedEvent(OutboxEvent event, long fence, int attempt, Instant leaseUntil) {

    public String eventId() {
        return event.eventId();
    }
}
