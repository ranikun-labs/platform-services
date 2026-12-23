package com.ranikunlabs.platform.foundation.outbox;

import java.util.List;

/**
 * DEAD 건의 한 페이지.
 *
 * @param records 이번 페이지의 건(시각·eventId 순). 발행됐을 수도 있는 건이 포함된다(README "DEAD의 의미").
 * @param nextCursor 다음 페이지를 요청할 불투명 커서. 더 읽을 것이 없으면 null.
 */
public record DeadPage(List<OutboxRecord> records, String nextCursor) {

    public DeadPage {
        records = List.copyOf(records);
    }
}
