package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;
import java.util.UUID;

/**
 * 연결 확인 기록(부록 M.7.3). 계정과 연결 요청마다 한 건이다. 읽기는 모두 일관된 읽기이고, 쓰기는 읽은 값이 그대로일 때만 성공한다.
 * 저장소 장애는 AccountStatusStoreException이다.
 */
public interface ConnectCodeStore {

    /** 연결 확인 기록의 위치. */
    record Key(UUID accountId, String interactionUid) {
        @Override
        public String toString() {
            return "Key[redacted]";
        }
    }

    /**
     * @param attempts   이 연결 요청에서 확인을 시도한 횟수. 새 코드를 받아도 이어 센다
     * @param sends      이 연결 요청에서 메일을 보낸 횟수
     * @param verifiedAt 확인한 시각(epoch 초). 확인 전이면 null
     */
    record Check(String clientId, String loginRef, String codeHash, long codeExpiresAt, int attempts, int sends, long lastSentAt,
                 Long verifiedAt) {

        public boolean sameLogin(String otherClientId, String otherLoginRef) {
            return clientId.equals(otherClientId) && loginRef.equals(otherLoginRef);
        }

        @Override
        public String toString() {
            return "Check[redacted]";
        }
    }

    Optional<Check> find(Key key);

    /** 이 계정이 소유한 확인된 이메일. 메일은 이 주소로만 보낸다. */
    Optional<String> verifiedEmail(UUID accountId);

    /** 이메일별 발송 횟수를 하나 올린다. 상한이면 false다. */
    boolean reserveSend(String email, long now);

    /** 이메일별 시도 횟수를 하나 올린다. 상한이면 false다. */
    boolean reserveAttempt(String email, long now);

    /** 이메일별 시도 상한에 닿았는지(읽기 전용). */
    boolean attemptsExhausted(String email, long now);

    /**
     * 새 코드를 쓴다. 시도 횟수는 건드리지 않는다.
     *
     * @param read 방금 읽은 기록. 없었으면 null
     * @return 그 사이 다른 요청이 코드를 바꿨거나 확인을 끝냈으면 false
     */
    boolean saveCode(Key key, Check read, Check next);

    /** 이 연결 요청의 시도 횟수를 하나 올린다. 그 사이 기록이 바뀌었으면 false다. */
    boolean raiseAttempts(Key key, Check read);

    /** 확인 표시와 감사 기록을 한 트랜잭션으로 쓴다. 이미 확인됐거나 코드가 바뀌었거나 만료됐으면 false다. */
    boolean markVerified(Key key, Check read, long now);

    /** 감사 한 건. {@code success}가 false면 거부다. */
    void audit(UUID accountId, String action, String clientId, boolean success, long now);
}
