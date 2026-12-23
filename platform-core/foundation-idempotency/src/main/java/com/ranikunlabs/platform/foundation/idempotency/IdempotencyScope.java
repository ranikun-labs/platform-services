package com.ranikunlabs.platform.foundation.idempotency;

import java.util.Objects;

/**
 * 멱등 키의 적용 범위. 같은 키라도 소유자(owner)나 연산(operation)이 다르면 서로 다른 요청이다.
 *
 * <p>세 값은 모두 호출자가 정한다. 빈 값은 허용하지 않는다(빈 범위가 여러 요청을 한 건으로 묶는 사고를 막는다).
 */
public record IdempotencyScope(String owner, String operation, String key) {

    public IdempotencyScope {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(key, "key");
        requireNonBlank(owner, "owner");
        requireNonBlank(operation, "operation");
        requireNonBlank(key, "key");
    }

    private static void requireNonBlank(String value, String name) {
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
