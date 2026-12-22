package com.ranikunlabs.platform.foundation.outbox;

import java.time.Duration;
import java.util.List;

/**
 * 릴레이 재시도·임대 정책. 모든 값은 호출자가 명시적으로 넘긴다. 이 모듈에는 기본값이 없다.
 *
 * <ul>
 *   <li>{@code maxAttempts}: 한 이벤트를 집는 최대 횟수. claim마다 1씩 오르고, 한도에 닿으면 다음 실패·만료에서 DEAD가 된다.</li>
 *   <li>{@code backoff}: 실패 n회째 뒤 대기 시간. n이 목록 길이를 넘으면 마지막 값을 쓴다. 지터는 없다.</li>
 *   <li>{@code leaseDuration}: claim 뒤 다른 릴레이가 같은 건을 집지 못하게 막는 시간.</li>
 * </ul>
 */
public record OutboxPolicy(int maxAttempts, List<Duration> backoff, Duration leaseDuration) {

    public OutboxPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (backoff == null || backoff.isEmpty()) {
            throw new IllegalArgumentException("backoff must have at least one entry (no hidden default)");
        }
        for (Duration step : backoff) {
            if (step == null || step.isNegative()) {
                throw new IllegalArgumentException("backoff entries must be non-negative");
            }
        }
        backoff = List.copyOf(backoff);
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive (no hidden default)");
        }
    }

    /** n회째 실패(1부터 셈) 뒤의 대기 시간. */
    public Duration backoffAfterFailure(int failedAttempt) {
        int index = Math.min(Math.max(failedAttempt, 1) - 1, backoff.size() - 1);
        return backoff.get(index);
    }
}
