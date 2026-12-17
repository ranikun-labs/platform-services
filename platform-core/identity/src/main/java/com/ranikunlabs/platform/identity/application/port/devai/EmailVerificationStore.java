package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;
import java.util.UUID;

/**
 * 이메일 인증 저장소 포트(store=dynamodb). 코드는 해시만 저장한다.
 *
 * <p>{@link #confirm}은 한 Transact로 코드 소비, INACTIVE→ACTIVE(version+1), EMAIL# 잠금의 verifiedAt, GRANT_PENDING# 표식,
 * 감사를 쓴다. 이 Transact는 devAiAccess를 쓰지 않는다(조건 f). 자격 부여는 별도 쓰기다.
 */
public interface EmailVerificationStore {

    /** @param lastAttemptAt 마지막으로 시도를 예약한 시각(epoch seconds). 시도가 한 번도 없으면 0 */
    record PendingCode(String codeHash, long expiresAt, int attempts, long issuedAt, long lastAttemptAt) {
    }

    Optional<PendingCode> read(UUID accountId);

    /**
     * 코드를 새로 쓴다(이전 코드는 대체). 누적 시도 횟수는 보통 되돌리지 않고 읽은 값({@code expectedAttempts})을 이어받는다
     * (재발급으로 시도 상한을 우회하지 못하게 한다). 임시 제한 시간이 지난 뒤에만 서비스가 {@code writtenAttempts}를 0으로 낮춘다.
     * 읽은 상태 그대로일 때만 쓴다: {@code previousIssuedAt}이 null이면 행이 없어야 하고,
     * 아니면 저장된 {@code issuedAt}과 시도 횟수가 읽은 값과 같아야 한다(동시 재발급이 쿨다운을 우회해 메일이 여러 통 나가지 않게 한다).
     *
     * @return 쓰면 true. 그 사이 다른 요청이 시도 횟수를 올려 조건이 어긋나면 false(코드를 보내지 않는다)
     */
    boolean issue(UUID accountId, String codeHash, long issuedAt, long expiresAt, int expectedAttempts, int writtenAttempts,
                  long lastAttemptAt, Long previousIssuedAt);

    /**
     * 코드를 비교하기 전에 시도 1회를 원자적으로 예약한다(UpdateItem attempts+1, lastAttemptAt=now). 코드 행이 있고 소비·만료되지 않았고
     * 시도 횟수가 상한 미만일 때만 성공한다. 동시 요청이 몇 건이든 성공 횟수는 상한을 넘지 않는다.
     *
     * @return 예약했으면 true. false면 즉시 거부한다
     */
    boolean reserveAttempt(UUID accountId, int maxAttempts, long now);

    ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts);

    enum ConfirmResult {
        CONFIRMED,
        /** 코드·횟수·만료·계정 상태 조건이 맞지 않았다(원인은 구분하지 않는다). */
        REJECTED
    }
}
