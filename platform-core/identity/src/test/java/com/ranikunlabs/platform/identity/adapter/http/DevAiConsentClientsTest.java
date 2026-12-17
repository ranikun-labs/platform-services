package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** G5 client 표: 기본은 빈 목록(전부 거부), 값은 설정에서만 온다. 실제 clientId·이름은 시험에도 지어 넣지 않는다(가짜 값만). */
class DevAiConsentClientsTest {

    @Test
    void emptyListRefusesEveryClient() {
        DevAiConsentClients clients = new DevAiConsentClients(new MockEnvironment());
        assertThatThrownBy(() -> clients.require("any-client", "read"))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(HandoffFailureException.Reason.INVALID_CLIENT));
    }

    @Test
    void registeredClientAcceptsSubsetsOfItsCapAndRefusesOtherTokens() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("platform.identity.dev-ai.consent-clients[0].client-id", "c1")
                .withProperty("platform.identity.dev-ai.consent-clients[0].name", "App One")
                .withProperty("platform.identity.dev-ai.consent-clients[0].scopes-cap", "a b");
        DevAiConsentClients clients = new DevAiConsentClients(env);
        assertThat(clients.require("c1", "a").name()).isEqualTo("App One");
        assertThat(clients.require("c1", "a b").name()).isEqualTo("App One");
        assertThatThrownBy(() -> clients.require("c1", "a c"))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(HandoffFailureException.Reason.INVALID_SCOPE));
        assertThatThrownBy(() -> clients.require("c2", "a")).isInstanceOf(HandoffFailureException.class);
    }

    @Test
    void nonCanonicalCapOrMissingNameFailsStartup() {
        MockEnvironment bad = new MockEnvironment()
                .withProperty("platform.identity.dev-ai.consent-clients[0].client-id", "c1")
                .withProperty("platform.identity.dev-ai.consent-clients[0].name", "App")
                .withProperty("platform.identity.dev-ai.consent-clients[0].scopes-cap", "b a");
        assertThatThrownBy(() -> new DevAiConsentClients(bad)).isInstanceOf(IllegalStateException.class);
    }
}
