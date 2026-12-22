package com.ranikunlabs.platform.foundation.outbox;

/**
 * 발행 포트. 이벤트 한 건을 외부 전송 수단으로 내보내고 결과를 돌려준다. 전송 수단(SQS, HTTP 등)은 구현체가 정한다.
 *
 * <p><b>전달 계약: 최소 한 번.</b> 발행이 성공한 뒤 완료 기록이 실패하거나 임대를 잃으면 같은 이벤트가 다시 발행된다.
 * 소비자는 {@code event_id}로 중복을 거르는 멱등 처리를 해야 한다. 이 포트는 정확히 한 번을 보장하지 않는다.
 *
 * <p><b>결과 해석.</b> 예외는 일시 실패로 본다({@link RetryableFailure}). 영구 실패는 구현체가 명시적으로 돌려준다.
 * 반환 사유({@code reason})는 저장소의 마지막 오류 문구가 된다. 이벤트 본문·개인 정보·비밀값을 넣지 않는다.
 */
public interface OutboxPublisher {

    /** 이벤트 한 건을 발행한다. 구현체가 던진 예외는 호출자가 일시 실패로 바꾼다. */
    PublishOutcome publish(OutboxEvent event);

    sealed interface PublishOutcome permits Published, RetryableFailure, PermanentFailure {
    }

    /** 발행 성공. */
    record Published() implements PublishOutcome {
    }

    /** 일시 실패. 시간이 지나면 다시 시도할 가치가 있다(네트워크, 제한 초과 등). */
    record RetryableFailure(String reason) implements PublishOutcome {
    }

    /** 영구 실패. 다시 시도해도 성공하지 않는다(잘못된 형식 등). */
    record PermanentFailure(String reason) implements PublishOutcome {
    }
}
