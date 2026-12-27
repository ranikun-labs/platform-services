package com.ranikunlabs.platform.documenthub.application.port;

/** 요청 횟수 한도를 넘었다. 누구의 요청인지는 담지 않는다. */
public final class RequestLimitExceededException extends RuntimeException {

    private final long retryAfterSeconds;

    /** @param retryAfterSeconds 다시 보낼 수 있을 때까지 남은 초. 1 이상이다. */
    public RequestLimitExceededException(long retryAfterSeconds) {
        super("RATE_LIMITED", null, false, false);
        if (retryAfterSeconds < 1) {
            throw new IllegalArgumentException("retryAfterSeconds must be positive");
        }
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
