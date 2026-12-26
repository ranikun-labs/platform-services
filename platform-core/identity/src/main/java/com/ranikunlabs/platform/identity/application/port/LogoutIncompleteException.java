package com.ranikunlabs.platform.identity.application.port;

import java.util.Objects;

/**
 * 로그아웃이 폐기 단계 중 하나를 확정하지 못했다는 뜻이다. 클라이언트는 같은 요청을 재시도할 수 있다(503).
 * 저장소 이름·토큰·계정 정보는 담지 않는다. 원인은 서버 로그에서만 단계 이름으로 본다.
 */
public final class LogoutIncompleteException extends RuntimeException {

    public enum Stage {
        /** 세션(refresh) 폐기가 확정되지 않았다. 토큰 차단은 시도하지 않았다. */
        SESSION_REVOCATION,
        /** 세션 폐기는 확정됐지만 현재 access token 차단이 실패했다. 재시도하면 차단만 다시 시도한다. */
        TOKEN_BLACKLIST
    }

    private final Stage stage;

    public LogoutIncompleteException(Stage stage, RuntimeException cause) {
        super("logout incomplete at " + Objects.requireNonNull(stage, "stage"), cause);
        this.stage = stage;
    }

    public Stage stage() {
        return stage;
    }
}
