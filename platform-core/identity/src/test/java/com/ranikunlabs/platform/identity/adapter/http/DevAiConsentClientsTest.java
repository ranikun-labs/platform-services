package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

    /** 공식 앱 주소(RPL-605): 형식은 통과하지만 설정에 행이 없으면 거부한다. 행이 있으면 상한 안에서만 받는다. */
    @Test
    void officialAddressesNeedARowAndKeepTheirCap() {
        for (String id : new String[] {DevAiConsentClients.CLAUDE_OFFICIAL, DevAiConsentClients.CHATGPT_OFFICIAL}) {
            assertThat(DevAiConsentClients.CLIENT_ID.matcher(id).matches()).isTrue();
            assertThatThrownBy(() -> new DevAiConsentClients(new MockEnvironment()).require(id, "mcp:read"))
                    .isInstanceOfSatisfying(HandoffFailureException.class,
                            e -> assertThat(e.reason()).isEqualTo(HandoffFailureException.Reason.INVALID_CLIENT));
        }
        DevAiConsentClients clients = new DevAiConsentClients(new MockEnvironment()
                .withProperty("platform.identity.dev-ai.consent-clients[0].client-id", DevAiConsentClients.CHATGPT_OFFICIAL)
                .withProperty("platform.identity.dev-ai.consent-clients[0].name", "ChatGPT")
                .withProperty("platform.identity.dev-ai.consent-clients[0].scopes-cap", "documents:create documents:read mcp:read"));
        assertThat(clients.require(DevAiConsentClients.CHATGPT_OFFICIAL, "documents:create documents:read mcp:read").name()).isEqualTo("ChatGPT");
        assertThatThrownBy(() -> clients.require(DevAiConsentClients.CHATGPT_OFFICIAL, "documents:delete mcp:read"))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(HandoffFailureException.Reason.INVALID_SCOPE));
        assertThatThrownBy(() -> clients.require(DevAiConsentClients.CLAUDE_OFFICIAL, "mcp:read")).isInstanceOf(HandoffFailureException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://chatgpt.com/oauth/client.json", "https://chatgpt.com/oauth/client.json/", "https://ChatGPT.com/oauth/client.json",
            "https://chatgpt.com/oauth/client.json?a=1", "https://chatgpt.com:443/oauth/client.json", "https://chatgpt.com/oauth/client%2Ejson",
            "https://a.chatgpt.com/oauth/client.json", "https://chatgptxcom/oauth/client.json", "https://chatgpt.com/oauth/client.json\n",
            "https://claude.ai/oauth/mcp-oauth-client-metadata/confidential_client", "https://example.test/client.json", "", "a.b"})
    void otherAddressesAreRefusedByFormat(String id) {
        assertThat(DevAiConsentClients.CLIENT_ID.matcher(id).matches()).isFalse();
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
