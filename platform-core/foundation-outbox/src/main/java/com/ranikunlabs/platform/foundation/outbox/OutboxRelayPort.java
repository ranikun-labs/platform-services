package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 릴레이 포트. 발행 대기 이벤트를 임대(claim)로 가져가고, 발행 완료나 실패를 세대(fence) 조건으로 기록한다.
 * 운영자용으로 DEAD 건을 조회하고 명시적으로 되돌린다.
 *
 * <p>모든 시각은 호출자가 넘긴다(테스트에서 시계를 고정하기 위해). 포트 안에서 현재 시각을 읽지 않는다.
 */
public interface OutboxRelayPort {

    /**
     * 시각 {@code now} 기준으로 집을 수 있는 이벤트를 최대 {@code limit}건 임대한다.
     * 집을 수 있는 조건: PENDING·RETRY_WAIT이고 dueAt ≤ now, 또는 LEASED이고 임대 만료 dueAt &lt; now.
     * 한도에 닿은 만료 임대는 임대하지 않고 DEAD로 바꾼다(마지막 오류 문구는 보존한다).
     *
     * <p><b>부분 반환 규칙.</b> 저장소 오류가 나도 이미 임대(커밋)한 건은 잃지 않는다. 한 건 이상 임대했으면 지금까지의
     * 결과를 돌려주고, 오류는 호출자에게 알리지 않은 채 관측자({@code OutboxObserver}, 어댑터별)에만 남긴다. 한 건도
     * 임대하지 못했으면 오류를 그대로 던진다. 깨진 항목은 건너뛰고 관측자에 알린다.
     * 깨진 항목의 격리를 위한 재읽기나 격리 쓰기가 실패해도 claim은 예외를 던지지 않는다. 이 실패는 관측자의
     * {@code quarantineFailed}로만 드러나며, 뒤 건의 임대는 계속된다. 위의 예외 규칙은 저장소 오류에 한정된다.
     * 반환이 {@code limit}보다 적다고 해서 대기 건이 없다는 뜻은 아니다. 다음 호출이 이어서 처리한다.
     *
     * <p><b>attempt의 의미.</b> {@code attempt}는 커밋된 임대 횟수다. 임대가 커밋되면 발행 시도 여부와 무관하게
     * 1 오른다. 임대 저장이 실패해 커밋되지 않았으면 세지 않는다.
     */
    List<ClaimedEvent> claimDue(Instant now, int limit, String relayId);

    /**
     * claim 한 번의 결과와 "조회 상한에 걸려 끝까지 읽지 못했는지"다. 빈 결과가 "끝까지 읽음"인지
     * "상한에 걸려 멈춤"인지 실행기가 구분하게 하려고 둔다. {@code pageLimitReached}가 true면 빈 결과도 전체가 비었다는 뜻이 아니다.
     */
    record ClaimBatch(List<ClaimedEvent> claimed, boolean pageLimitReached) {
        public ClaimBatch {
            claimed = List.copyOf(claimed);
        }
    }

    /**
     * {@link #claimDue}와 같되 상한 도달 여부를 함께 준다. 기본 구현은 상한 도달을 알 수 없으므로 false다.
     * 상한이 있는 구현은 재정의한다.
     */
    default ClaimBatch claimBatch(Instant now, int limit, String relayId) {
        return new ClaimBatch(claimDue(now, limit, relayId), false);
    }

    /**
     * 발행 완료를 기록한다. 임대 세대가 저장소 값과 같을 때만 PUBLISHED로 바꾸고 true를 돌려준다.
     * 임대 만료 시각이 지났어도 아무도 인수하지 않았다면 받아들인다(이미 외부로 나간 발행을 버리지 않기 위해서다).
     * false는 "다른 릴레이가 인수했다" 또는 "이미 DEAD다"일 수 있다. DEAD인 경우 외부 발행은 이미 나갔을 수 있다.
     */
    boolean markPublished(ClaimedEvent claimed, Instant now);

    /**
     * 발행 실패를 기록한다. 세대가 맞으면 재시도 대기 또는 DEAD로 바꾸고, 마지막 오류 문구는 이 {@code reason}으로 고친다.
     * 세대가 맞지 않으면 LostLease이고 아무 것도 바꾸지 않는다.
     */
    FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason);

    /**
     * DEAD 건을 커서 기준으로 한 페이지 조회한다. 커서가 null이면 처음부터다. 커서는 {@link DeadPage#nextCursor()}에서만 받는다.
     * 조회 결과는 시도 중인 건의 상태를 보장하지 않는다(읽기 시점의 DEAD 건).
     */
    DeadPage listDead(String cursor, int limit);

    /**
     * 운영자가 DEAD 건을 재처리 대기(PENDING)로 되돌린다. 조건: 현재 DEAD이고 세대가 {@code expectedFence}와 같을 때만.
     * 되돌리면 세대(fence)를 1 올리고, 시도 횟수(attempt)를 0으로 리셋하며(새 재처리 주기의 시작), 마지막 오류 문구는 보존한다.
     * 되돌린 건은 {@code now}부터 claim된다. 조건이 맞지 않으면 false이고 아무 것도 바꾸지 않는다.
     * 이 메서드는 발행 여부를 확인하지 않는다. DEAD 건에는 이미 발행됐을 수 있는 건이 들어 있으므로, 소비자 멱등성이 전제다.
     */
    boolean requeueDead(String eventId, long expectedFence, Instant now);

    /** 현재 상태를 읽는다. 진단과 시험용이며 릴레이 판단에는 쓰지 않는다. */
    Optional<OutboxRecord> find(String eventId);
}
