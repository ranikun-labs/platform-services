package com.ranikunlabs.platform.foundation.dynamo;

/**
 * 트랜잭션 쓰기가 조건 실패·충돌로 끝나지 않고 저장소 오류로 끝났을 때 던진다(fail-closed).
 * 호출자는 캐시나 마지막 값으로 대체하지 않는다. 제품별 예외로 감싸는 것은 호출자의 책임이다.
 */
public class TransactionStoreException extends RuntimeException {

    public TransactionStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
