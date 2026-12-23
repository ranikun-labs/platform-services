package com.ranikunlabs.platform.foundation.idempotency;

/**
 * 원자 쓰기가 저장소 조건으로 거절되어 아무것도 커밋되지 않았음을 뜻한다(예: 같은 리소스 ID가 이미 있음,
 * 충돌 재시도 상한 초과). 저장소 고유 예외(SQL·AWS)는 이 타입으로 바꿔서 던진다.
 */
public class IdempotentWriteRejectedException extends RuntimeException {

    public IdempotentWriteRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
