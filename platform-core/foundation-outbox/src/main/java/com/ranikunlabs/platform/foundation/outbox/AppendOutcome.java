package com.ranikunlabs.platform.foundation.outbox;

/** 단독 idempotent 기록(appendIdempotent)의 결과. 트랜잭션 기록(stage)은 중복이면 전체를 거부한다. */
public enum AppendOutcome {
    /** 새로 기록했다. */
    APPENDED,
    /** 같은 eventId와 같은 내용이 이미 있다. 아무 것도 바꾸지 않는다(상태도 되돌리지 않는다). */
    ALREADY_PRESENT_SAME_CONTENT,
    /** 같은 eventId에 다른 내용이 있다. 기존 기록을 바꾸지 않고 거부한다. */
    CONFLICT_DIFFERENT_CONTENT
}
