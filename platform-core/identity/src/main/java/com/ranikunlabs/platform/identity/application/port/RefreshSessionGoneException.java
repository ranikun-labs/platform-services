package com.ranikunlabs.platform.identity.application.port;

/**
 * 회전하려던 세션이 이미 회전·회수·폐기돼 쓸 수 없다. 저장소 장애({@link TokenSessionStoreException})가 아니다.
 */
public final class RefreshSessionGoneException extends IllegalStateException {

    public RefreshSessionGoneException(String message) {
        super(message);
    }
}
