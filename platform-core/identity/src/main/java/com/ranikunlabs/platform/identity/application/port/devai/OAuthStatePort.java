package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;

/**
 * Google 인가 요청 상태 저장 포트(RPL-557). 키는 state 원문이 아니라 그 SHA-256 해시다.
 * 항목은 5분 뒤 만료하고, consume은 조건부 갱신으로 한 번만 성공한다(재사용 방지).
 */
public interface OAuthStatePort {

    /** 같은 해시가 이미 있으면 실패한다(무작위 state 충돌·재저장 방지). 장애는 AccountStatusStoreException. */
    void save(String stateHash, OAuthState state);

    /** 있고 만료 전이면 소비 표시를 남기고 값을 돌려준다. 없거나 만료·이미 소비됐으면 empty. */
    Optional<OAuthState> consume(String stateHash, long now);

    /**
     * @param bindingCookieHash 브라우저 결합 쿠키 값의 SHA-256 hex. 원문 쿠키는 저장하지 않는다.
     */
    record OAuthState(String codeVerifier, String nonce, String consentClientId, String interactionUid, String bindingHash,
                      String scope, String bindingCookieHash, long expiresAt) {
        @Override
        public String toString() {
            return "OAuthState[redacted]";
        }
    }
}
