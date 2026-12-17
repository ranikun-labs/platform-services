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

    record PendingCode(String codeHash, long expiresAt, int attempts, long issuedAt) {
    }

    Optional<PendingCode> read(UUID accountId);

    /** 코드를 새로 쓴다(이전 코드는 대체). */
    void issue(UUID accountId, String codeHash, long issuedAt, long expiresAt);

    /** 실패 횟수를 관찰값에서 1 올린다. 경합으로 조건이 어긋나면 조용히 넘어간다(상한은 confirm 조건에서도 막는다). */
    void recordFailedAttempt(UUID accountId, int observedAttempts);

    ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts);

    enum ConfirmResult {
        CONFIRMED,
        /** 코드·횟수·만료·계정 상태 조건이 맞지 않았다(원인은 구분하지 않는다). */
        REJECTED
    }
}
