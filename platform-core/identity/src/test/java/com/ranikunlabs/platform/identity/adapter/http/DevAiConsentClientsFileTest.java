package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * G5 client 표의 파일 방식(RPL-393). 실제 파일의 값은 앱별 기대값으로 고정한다. 값을 바꾸려면 파일과 이 시험이 함께 바뀐다.
 * 시험 값은 계약 DEC-177에 있는 값만 쓴다.
 */
class DevAiConsentClientsFileTest {

    private static final String CLAUDE_ID = "devai-claude";
    private static final String CLAUDE_NAME = "Claude (claude.ai)";
    private static final String CLAUDE_CAP = "mcp:read";
    private static final String REAL_FILE = DevAiConsentClientsFile.RESOURCE;

    /** 파일 방식 설정만 있는 환경(환경 값 목록 없음). */
    private static MockEnvironment fileSource() {
        return new MockEnvironment().withProperty(DevAiConsentClients.SOURCE, "file");
    }

    /** 환경 값 방식으로 같은 값을 넣은 환경. */
    private static MockEnvironment envWithClaude() {
        return new MockEnvironment()
                .withProperty(DevAiConsentClients.PREFIX + "[0].client-id", CLAUDE_ID)
                .withProperty(DevAiConsentClients.PREFIX + "[0].name", CLAUDE_NAME)
                .withProperty(DevAiConsentClients.PREFIX + "[0].scopes-cap", CLAUDE_CAP);
    }

    private static String row(String id, String name, String cap) {
        return "{\"clientId\":\"" + id + "\",\"name\":\"" + name + "\",\"scopesCap\":\"" + cap + "\"}";
    }

    private static String file(String rows) {
        return "{\"clients\":[" + rows + "]}";
    }

    /** 결과를 문자열로 바꾼다. 성공이면 이름과 상한 토큰, 거부이면 사유 이름. 두 방식의 결과를 같은 기준으로 비교한다. */
    private static String outcome(DevAiConsentClients clients, String id, String scope) {
        try {
            DevAiConsentClients.Client client = clients.require(id, scope);
            return "ok " + client.name() + " " + new TreeSet<>(client.scopeCap());
        } catch (HandoffFailureException refused) {
            return refused.reason().name();
        }
    }

    @Test
    void shippedFileFixesTheExpectedValueForEachApp() {
        List<DevAiConsentClients.Entry> entries = DevAiConsentClientsFile.parse(DevAiConsentClientsFile.load(REAL_FILE));
        assertThat(entries).containsExactly(new DevAiConsentClients.Entry(CLAUDE_ID, CLAUDE_NAME, CLAUDE_CAP));
    }

    @Test
    void fileModeAndEnvModeGiveTheSameResultsForTheSameValues() {
        DevAiConsentClients fromFile = new DevAiConsentClients(fileSource(), () -> DevAiConsentClientsFile.load(REAL_FILE));
        DevAiConsentClients fromEnv = new DevAiConsentClients(envWithClaude());
        String[][] cases = {
                {CLAUDE_ID, "mcp:read"},
                {CLAUDE_ID, "mcp:write"},
                {CLAUDE_ID, ""},
                {"unknown-app", "mcp:read"},
        };
        for (String[] c : cases) {
            assertThat(outcome(fromFile, c[0], c[1])).as(c[0] + " / " + c[1])
                    .isEqualTo(outcome(fromEnv, c[0], c[1]));
        }
        assertThat(outcome(fromFile, CLAUDE_ID, CLAUDE_CAP)).isEqualTo("ok " + CLAUDE_NAME + " [mcp:read]");
    }

    @Test
    void defaultSourceIsEnvAndDoesNotReadTheFile() {
        DevAiConsentClients clients = new DevAiConsentClients(envWithClaude(), () -> {
            throw new AssertionError("the file must not be read in env mode");
        });
        assertThat(outcome(clients, CLAUDE_ID, CLAUDE_CAP)).isEqualTo("ok " + CLAUDE_NAME + " [mcp:read]");
        // 빈 값도 기본(env)과 같다
        DevAiConsentClients blank = new DevAiConsentClients(
                new MockEnvironment().withProperty(DevAiConsentClients.SOURCE, ""), () -> {
                    throw new AssertionError("the file must not be read for a blank source");
                });
        assertThat(outcome(blank, CLAUDE_ID, CLAUDE_CAP)).isEqualTo(HandoffFailureException.Reason.INVALID_CLIENT.name());
    }

    @Test
    void unknownClientIsRefusedInFileMode() {
        DevAiConsentClients clients = new DevAiConsentClients(fileSource(), () -> DevAiConsentClientsFile.load(REAL_FILE));
        assertThat(outcome(clients, "unknown-app", CLAUDE_CAP)).isEqualTo(HandoffFailureException.Reason.INVALID_CLIENT.name());
        assertThat(outcome(clients, CLAUDE_ID, "mcp:write")).isEqualTo(HandoffFailureException.Reason.INVALID_SCOPE.name());
    }

    @Test
    void fileModeWithAnEnvListRefusesStartup() {
        MockEnvironment both = envWithClaude().withProperty(DevAiConsentClients.SOURCE, "file");
        assertThatThrownBy(() -> new DevAiConsentClients(both, () -> DevAiConsentClientsFile.load(REAL_FILE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be used together");
    }

    @ParameterizedTest
    @ValueSource(strings = {"catalog", "FILE", "files", "true"})
    void unknownSourceValueRefusesStartup(String value) {
        MockEnvironment env = new MockEnvironment().withProperty(DevAiConsentClients.SOURCE, value);
        assertThatThrownBy(() -> new DevAiConsentClients(env, () -> DevAiConsentClientsFile.load(REAL_FILE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be env or file");
    }

    @Test
    void missingFileRefusesStartup() {
        assertThatThrownBy(() -> new DevAiConsentClients(fileSource(),
                () -> DevAiConsentClientsFile.load("/dev-ai-auth/no-such-consent-clients.json")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is missing");
    }

    @Test
    void malformedFileRefusesStartup() {
        String[] malformed = {
                "",
                "{",
                "[]",
                "{\"clients\":[]}",
                "{\"clients\":{}}",
                "{\"clients\":[" + row(CLAUDE_ID, CLAUDE_NAME, CLAUDE_CAP) + "],\"extra\":1}",
                "{\"clients\":[{\"clientId\":\"" + CLAUDE_ID + "\",\"name\":\"" + CLAUDE_NAME + "\"}]}",
                "{\"clients\":[{\"clientId\":\"" + CLAUDE_ID + "\",\"name\":\"" + CLAUDE_NAME + "\",\"scopesCap\":\"" + CLAUDE_CAP + "\",\"extra\":\"x\"}]}",
                "{\"clients\":[{\"clientId\":\"" + CLAUDE_ID + "\",\"name\":1,\"scopesCap\":\"" + CLAUDE_CAP + "\"}]}",
                file(row(CLAUDE_ID, " ", CLAUDE_CAP)),
                file(row("bad id", CLAUDE_NAME, CLAUDE_CAP)),
                file(row("https://example.test/client.json", CLAUDE_NAME, CLAUDE_CAP)),
                file(row(CLAUDE_ID, CLAUDE_NAME, "mcp:read mcp:read")),
                file(row(CLAUDE_ID, CLAUDE_NAME, "")),
                file(row(CLAUDE_ID, CLAUDE_NAME, "mcp:read ")),
        };
        for (String json : malformed) {
            assertThatThrownBy(() -> DevAiConsentClientsFile.parse(json)).as(json)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void duplicateClientIdInFileRefusesStartup() {
        String json = file(row(CLAUDE_ID, CLAUDE_NAME, CLAUDE_CAP) + "," + row(CLAUDE_ID, "Other", CLAUDE_CAP));
        assertThatThrownBy(() -> new DevAiConsentClients(fileSource(), () -> json))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("duplicate client-id");
    }

    @Test
    void permissionNamesOutsideTheKnownListAreRefused() {
        String[] unknownCaps = {"documents:read mcp:read", "mcp:write", "mcp:read mcp:write"};
        for (String cap : unknownCaps) {
            assertThatThrownBy(() -> DevAiConsentClientsFile.parse(file(row(CLAUDE_ID, CLAUDE_NAME, cap)))).as(cap)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not know");
        }
    }
}
