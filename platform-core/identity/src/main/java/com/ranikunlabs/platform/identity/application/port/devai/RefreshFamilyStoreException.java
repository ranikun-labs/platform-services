package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * refresh family 저장소의 읽기·쓰기 장애(타임아웃·SDK 실패·행 해석 실패). 판정 경로에서는 fail-closed로 503에 대응한다.
 * 장애를 이유로 family를 폐기하지 않는다.
 */
public class RefreshFamilyStoreException extends RuntimeException {

    public RefreshFamilyStoreException(String message, Throwable cause) {
        super(message, cause);
    }

    public RefreshFamilyStoreException(String message) {
        super(message);
    }
}
