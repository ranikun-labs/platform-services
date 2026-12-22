package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 릴레이 포트. 발행 대기 이벤트를 임대(claim)로 가져가고, 발행 완료나 실패를 세대(fence) 조건으로 기록한다.
 *
 * <p>모든 시각은 호출자가 넘긴다(테스트에서 시계를 고정하기 위해). 포트 안에서 현재 시각을 읽지 않는다.
 */
public interface OutboxRelayPort {

    /**
     * 시각 {@code now} 기준으로 집을 수 있는 이벤트를 최대 {@code limit}건 임대한다.
     * 집을 수 있는 조건: PENDING·RETRY_WAIT이고 dueAt ≤ now, 또는 LEASED이고 임대 만료 dueAt < now.
     * 한도에 닿은 만료 임대는 임대하지 않고 DEAD로 바꾼다.
     */
    List<ClaimedEvent> claimDue(Instant now, int limit, String relayId);

    /**
     * 발행 완료를 기록한다. 임대 세대가 저장소 값과 같을 때만 PUBLISHED로 바꾸고 true를 돌려준다.
     * 임대 만료 시각이 지났어도 아무도 인수하지 않았다면 받아들인다(이미 외부로 나간 발행을 버리지 않기 위해서다).
     */
    boolean markPublished(ClaimedEvent claimed, Instant now);

    /** 발행 실패를 기록한다. 세대가 맞으면 재시도 대기 또는 DEAD로 바꾼다. 맞지 않으면 LostLease. */
    FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason);

    /** 현재 상태를 읽는다. 진단과 시험용이며 릴레이 판단에는 쓰지 않는다. */
    Optional<OutboxRecord> find(String eventId);
}
