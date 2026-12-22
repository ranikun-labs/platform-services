package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;

/** 발행 실패 기록(markFailed)의 결과. */
public sealed interface FailureOutcome permits FailureOutcome.RetryScheduled, FailureOutcome.Dead, FailureOutcome.LostLease {

    /** 재시도 대기로 바꿨다. nextAt 전에는 claim되지 않는다. */
    record RetryScheduled(Instant nextAt) implements FailureOutcome {
    }

    /** 시도 한도에 닿아 DEAD로 바꿨다. 운영자 확인 대상이다. */
    record Dead() implements FailureOutcome {
    }

    /** 임대 세대가 맞지 않는다. 다른 릴레이가 인수했으므로 이 실패 기록은 버렸다. */
    record LostLease() implements FailureOutcome {
    }
}
