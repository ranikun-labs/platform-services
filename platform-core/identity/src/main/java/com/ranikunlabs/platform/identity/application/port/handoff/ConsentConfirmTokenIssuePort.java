package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.UUID;

/**
 * Issues the one-time G4 consent confirmation token (contract §10.2 G4, RPL-447).
 *
 * <p>The raw token is returned once to the consent screen. The adapter stores only a one-way hash of it, bound to
 * the account, the SHA-256 of the presented Bearer access token (RPL-447), the interaction, and the client. The token
 * lives for the lifetime that the adapter was built with (300 seconds in production).
 */
public interface ConsentConfirmTokenIssuePort {

    /**
     * Refuses to issue anything. The production default until an adapter is wired, so issuance fails closed.
     */
    ConsentConfirmTokenIssuePort DENY_ALL = (accountId, clientId, interactionUid, bearerSha256, scope) -> {
        throw new ConsentConfirmTokenStoreUnavailableException("consent token issuance is not wired", null);
    };

    /**
     * @param bearerSha256 lowercase hex SHA-256 of the raw Bearer access token. The raw Bearer is never passed in.
     * @param scope        the canonical interaction scope the token is bound to (contract G4, G5). Never widened later.
     * @return the raw token, which is a secret and must never be logged or stored
     * @throws ConsentConfirmTokenStoreUnavailableException when the store cannot record the token
     */
    String issue(UUID accountId, String clientId, String interactionUid, String bearerSha256, String scope);

    /**
     * Google 로그인의 연결 확인이 이 로그인·연결 요청·앱에 유효한지(부록 M.7.3). 이 기록을 읽지 못하는 저장소는 언제나 false다(fail-closed).
     *
     * @throws ConsentConfirmTokenStoreUnavailableException when the store cannot be read
     */
    default boolean connectConfirmed(UUID accountId, String clientId, String interactionUid, String loginRef) {
        return false;
    }
}
