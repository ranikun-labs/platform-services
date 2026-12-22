package com.ranikunlabs.platform.foundation.outbox;

/**
 * 트랜잭션 기록에 이미 있는 eventId가 들어 있을 때 던진다. 같은 트랜잭션의 업무 쓰기도 함께 취소된다(원자성).
 * 호출자는 같은 이벤트를 재기록하지 말고, 이미 기록된 것인지 {@code appendIdempotent}로 확인한다.
 */
public class OutboxConflictException extends RuntimeException {

    public OutboxConflictException(String message) {
        super(message);
    }
}
