package com.ranikunlabs.platform.documenthub.adapter.http;

import java.util.Objects;

/** 계정 확인 거부. 토큰 값이나 자세한 이유는 담지 않는다. */
public final class AccountRejectedException extends RuntimeException {

    /** 이름이 외부 응답 코드와 같다. */
    public enum Reason {
        UNAUTHENTICATED,
        DEV_AI_NOT_GRANTED
    }

    private final Reason reason;

    public AccountRejectedException(Reason reason) {
        super(Objects.requireNonNull(reason, "reason").name(), null, false, false);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
