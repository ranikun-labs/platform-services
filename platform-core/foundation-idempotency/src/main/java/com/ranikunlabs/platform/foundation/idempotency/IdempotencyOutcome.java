package com.ranikunlabs.platform.foundation.idempotency;

/**
 * 멱등 생성의 결과. 호출자는 세 가지 중 하나로 응답한다.
 *
 * <ul>
 *   <li>{@link Created}: 이번 요청이 리소스를 만들었다. 처음 응답(201 계열)을 낸다.</li>
 *   <li>{@link Replayed}: 같은 키·같은 지문의 기록이 이미 있다. 저장된 리소스 ID로 처음 응답을 재생한다(새로 만들지 않는다).</li>
 *   <li>{@link KeyReused}: 같은 키인데 지문이 다르다. 충돌이므로 409로 거절하고 아무것도 쓰지 않는다.</li>
 * </ul>
 */
public sealed interface IdempotencyOutcome permits IdempotencyOutcome.Created, IdempotencyOutcome.Replayed,
        IdempotencyOutcome.KeyReused {

    record Created(String resourceId) implements IdempotencyOutcome {
    }

    record Replayed(String resourceId) implements IdempotencyOutcome {
    }

    record KeyReused() implements IdempotencyOutcome {
    }
}
