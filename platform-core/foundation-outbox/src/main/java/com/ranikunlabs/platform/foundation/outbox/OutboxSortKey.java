package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * 정렬 키 형식. 저장소 어댑터와 인메모리 어댑터가 같은 순서·같은 커서 의미를 가지도록 한 곳에 둔다.
 * 시각은 고정폭 밀리초 UTC라 문자열 사전순이 시간순이다. 커서는 불투명한 문자열이며 호출자는 해석하지 않는다.
 */
public final class OutboxSortKey {

    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private OutboxSortKey() {
    }

    /** 시각과 eventId로 정렬 키를 만든다. eventId 문자는 '#'보다 크므로 같은 시각 안에서도 전체 순서가 정해진다. */
    public static String of(Instant at, String eventId) {
        return TIME.format(at.truncatedTo(ChronoUnit.MILLIS)) + "#" + eventId;
    }
}
