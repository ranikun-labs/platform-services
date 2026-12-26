package com.ranikunlabs.platform.foundation.idempotency;

/**
 * 저장된 멱등 기록. 응답 본문은 저장하지 않는다. 재생 때는 {@link #resourceId()}로 현재 리소스를 다시 읽는다.
 */
public record IdempotencyRecord(IdempotencyScope scope, String fingerprint, String resourceId) {

    public IdempotencyRecord {
        java.util.Objects.requireNonNull(scope, "scope");
        RequestFingerprint.requireWellFormed(fingerprint);
        java.util.Objects.requireNonNull(resourceId, "resourceId");
    }
}
