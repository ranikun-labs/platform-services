package com.ranikunlabs.platform.identity.application.port.handoff;

import java.util.UUID;

/**
 * Issues the one-time G4 consent confirmation token (contract §10.2 G4, RPL-447).
 *
 * <p>The raw token is returned once to the consent screen. The adapter stores only a one-way hash of it, bound to
 * the authenticated session (the account id is used as the session value, see the PR), the interaction, and the
 * client. The token lives for the lifetime that the adapter was built with (300 seconds in production).
 */
public interface ConsentConfirmTokenIssuePort {

    /**
     * Refuses to issue anything. The production default until an adapter is wired, so issuance fails closed.
     */
    ConsentConfirmTokenIssuePort DENY_ALL = (accountId, clientId, interactionUid) -> {
        throw new ConsentConfirmTokenStoreUnavailableException("consent token issuance is not wired", null);
    };

    /**
     * @return the raw token, which is a secret and must never be logged or stored
     * @throws ConsentConfirmTokenStoreUnavailableException when the store cannot record the token
     */
    String issue(UUID accountId, String clientId, String interactionUid);
}
