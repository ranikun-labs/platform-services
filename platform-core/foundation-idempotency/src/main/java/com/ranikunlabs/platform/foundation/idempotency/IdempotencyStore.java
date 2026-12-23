package com.ranikunlabs.platform.foundation.idempotency;

import java.util.Optional;

/**
 * 저장소 중립 멱등 생성 포트. PostgreSQL·DynamoDB 등 구현은 이 계약만 지킨다.
 *
 * <p>계약:
 * <ol>
 *   <li>{@link #createOnce}는 업무 쓰기(리소스 생성)와 멱등 기록(guard)을 <b>하나의 원자 단위</b>로 쓴다.
 *       둘 중 하나라도 거절되면 아무것도 남지 않는다. 기록만 남거나 리소스만 남는 상태는 없다.</li>
 *   <li>리소스 ID는 호출자가 요청마다 새로 만든다. 재생 요청의 후보 ID는 버려지며, 저장소는 승자의 ID를 돌려준다.</li>
 *   <li>같은 범위 + 같은 지문: 이미 있으면 {@link IdempotencyOutcome.Replayed}, 없으면 생성.</li>
 *   <li>같은 범위 + 다른 지문: {@link IdempotencyOutcome.KeyReused}. 아무것도 쓰지 않는다.</li>
 *   <li>동시에 같은 범위가 와도 리소스는 한 건만 생긴다. 나머지는 Replayed 또는 KeyReused다.</li>
 *   <li>잘못된 지문 형식은 {@link IllegalArgumentException}으로 쓰기 전에 거절한다.</li>
 * </ol>
 */
public interface IdempotencyStore {

    /**
     * @throws IdempotentWriteRejectedException 업무 쓰기나 기록 쓰기가 저장소 조건으로 거절되어 전체가 롤백된 경우.
     *         호출자는 같은 요청을 다시 보내도 되는지 판단한다(재시도 시 후보 ID는 새로 만든다).
     */
    IdempotencyOutcome createOnce(IdempotencyScope scope, String requestFingerprint, String resourceId);

    /** 범위의 기록을 읽는다(강한 일관성 읽기여야 한다). 없으면 빈 값. */
    Optional<IdempotencyRecord> find(IdempotencyScope scope);
}
