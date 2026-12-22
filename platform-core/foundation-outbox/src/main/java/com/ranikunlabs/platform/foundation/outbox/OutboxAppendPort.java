package com.ranikunlabs.platform.foundation.outbox;

/**
 * 기록(append) 포트. 저장소와 무관하며 호출자의 트랜잭션 {@code T} 안에 기록을 넣는다.
 *
 * <p>{@code stage}는 커밋하지 않는다. 커밋은 호출자가 업무 쓰기와 함께 한다. 그래야 "업무 변경은 됐는데 이벤트가 없다"
 * 또는 그 반대가 생기지 않는다.
 *
 * @param <T> 저장소별 트랜잭션 표현. 인메모리는 {@code InMemoryOutboxAdapter.Transaction}, DynamoDB는 항목 목록이다.
 */
public interface OutboxAppendPort<T> {

    /** 호출자 트랜잭션에 기록을 추가한다. 같은 eventId가 이미 있으면 커밋 시점에 전체가 거부된다. */
    void stage(T transaction, OutboxEvent event);

    /** 단독 트랜잭션으로 idempotent하게 기록한다. 같은 내용 재기록은 상태를 건드리지 않는다. */
    AppendOutcome appendIdempotent(OutboxEvent event);
}
