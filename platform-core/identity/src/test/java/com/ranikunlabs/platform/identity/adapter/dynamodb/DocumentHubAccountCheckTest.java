package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DocumentHubAccountCheckConfiguration;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiDisconnectAccessIssuer;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.adapter.accountcheck.DocumentHubAccountCheck;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제 조립(Dev AI 로그인 구성)으로 확인한다. 저장소만 메모리다. */
class DocumentHubAccountCheckTest {

    private static final String ON = "platform.identity.document-hub-account-check.enabled=true";
    private static final String UNAUTHENTICATED = "{\"error\":\"UNAUTHENTICATED\"}";
    private static final String NOT_GRANTED = "{\"error\":\"DEV_AI_NOT_GRANTED\"}";
    private static final String UNAVAILABLE = "{\"error\":\"TEMPORARILY_UNAVAILABLE\"}";

    private final DevAiDisconnectDynamoFlowTest.Env env = new DevAiDisconnectDynamoFlowTest.Env();
    private final UUID account = UUID.randomUUID();

    @Test
    void aLoggedInAccountIsReturnedAndNothingElse() {
        status(Map.of());
        run(check -> assertThat(ask(check, token())).isEqualTo("{\"accountId\":\"" + account + "\"}"));
    }

    @Test
    void theAccountIsReadAgainOnEveryCall() {
        status(Map.of());
        String token = token();
        run(check -> {
            assertThat(ask(check, token)).contains(account.toString());
            status(Map.of("devAiAccess", s("REVOKED")));
            assertThat(ask(check, token)).isEqualTo(NOT_GRANTED);
        });
    }

    @Test
    void expiredForgedAndForeignTokensAreUnauthenticated() {
        status(Map.of());
        byte[] otherKey = SecureTokenGenerator.bytes(48);
        String valid = token();
        run(check -> {
            assertThat(ask(check, issue(otherKey, "urn:test:issuer", "test-audience"))).isEqualTo(UNAUTHENTICATED);
            assertThat(ask(check, valid.substring(0, valid.lastIndexOf('.') + 1))).isEqualTo(UNAUTHENTICATED);
            assertThat(ask(check, "opaque-ai-connection-token")).isEqualTo(UNAUTHENTICATED);
            // 서명 키가 같아도 다른 용도의 토큰은 받지 않는다.
            assertThat(ask(check, issue(env.signingKey, "urn:test:other", "test-audience"))).isEqualTo(UNAUTHENTICATED);
            for (String audience : new String[] {"finance", "carelog"}) {
                assertThat(ask(check, issue(env.signingKey, "urn:test:issuer", audience))).isEqualTo(UNAUTHENTICATED);
            }
            assertThat(ask(check, new DevAiDisconnectAccessIssuer(() -> env.signingKey, "urn:test:issuer",
                    DevAiDisconnectAccessIssuer.AUDIENCE, "test-audience", env.clock)
                    .issue(account, now(), env.clock.instant().plusSeconds(600)).value())).isEqualTo(UNAUTHENTICATED);

            assertThat(answer(check, "{\"authorization\":\"" + valid + "\"}")).isEqualTo(UNAUTHENTICATED);
            assertThat(answer(check, "{\"authorization\":\"\"}")).isEqualTo(UNAUTHENTICATED);

            assertThat(ask(check, valid)).contains(account.toString());
            env.clock.now = env.clock.now.plusSeconds(1800 + 11);
            assertThat(ask(check, valid)).isEqualTo(UNAUTHENTICATED);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"revokedAfter", "mcpRevokedAfter"})
    void aTokenIssuedAtOrBeforeARevocationIsUnauthenticated(String marker) {
        String token = token();
        status(Map.of(marker, n(now())));
        run(check -> {
            assertThat(ask(check, token)).isEqualTo(UNAUTHENTICATED);
            env.clock.now = env.clock.now.plusSeconds(1);
            assertThat(ask(check, token())).contains(account.toString());
        });
    }

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "ACTIVE")
    void accountsThatAreNotActiveAreRefused(AccountStatus blocked) {
        status(Map.of("accountStatus", s(blocked.name())));
        run(check -> assertThat(ask(check, token())).isEqualTo(NOT_GRANTED));
    }

    @Test
    void accountsWithoutTheRightAreRefused() {
        run(check -> {
            assertThat(ask(check, token())).as("상태 행 없음").isEqualTo(NOT_GRANTED);
            for (String value : new String[] {"REVOKED", "granted", "UNKNOWN"}) {
                status(Map.of("devAiAccess", s(value)));
                assertThat(ask(check, token())).isEqualTo(NOT_GRANTED);
            }
            status(Map.of());
            env.db.putItem(PutItemRequest.builder().tableName("identity").item(Map.of(
                    "pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"))).build());
            assertThat(ask(check, token())).as("끝나지 않은 회수").isEqualTo(NOT_GRANTED);
        });
    }

    @Test
    void storageFailureIsNeverAnAccountOrALoginProblem() {
        status(Map.of());
        run(check -> {
            env.failReads.set(true);
            assertThat(ask(check, token())).isEqualTo(UNAVAILABLE);
            env.failReads.set(false);
            status(Map.of("accountStatus", s("BROKEN")));
            assertThat(ask(check, token())).isEqualTo(UNAVAILABLE);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{}", "not json", "{\"authorization\":null}", "{\"authorization\":1}",
            "{\"accountId\":\"00000000-0000-4000-8000-000000000000\"}",
            "{\"authorization\":\"Bearer a\",\"accountId\":\"00000000-0000-4000-8000-000000000000\"}",
            "{\"path\":\"/api/v1/auth/dev-ai/session/login\",\"httpMethod\":\"POST\"}"})
    void anythingButTheAgreedRequestIsUnavailable(String request) {
        run(check -> assertThat(answer(check, request)).isEqualTo(UNAVAILABLE));
    }

    @Test
    void oversizedRequestIsRefused() {
        run(check -> assertThat(ask(check, "a".repeat(17 * 1024))).isEqualTo(UNAVAILABLE));
    }

    @Test
    void neitherTokenNorAccountReachesTheLog() {
        status(Map.of());
        String token = token();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.addAppender(logs);
        try {
            run(check -> {
                ask(check, token);
                answer(check, "{\"authorization\":\"Bearer " + token + "\",\"x\":1}");
                env.failReads.set(true);
                ask(check, token);
            });
        } finally {
            root.detachAppender(logs);
        }
        assertThat(logs.list).isNotEmpty().noneMatch(event -> event.getFormattedMessage().contains(token)
                || event.getFormattedMessage().contains(account.toString()));
    }

    /** 기본은 꺼짐이고, 켜도 더해지는 것은 이 확인 하나뿐이다. */
    @Test
    void offByDefaultAndSwitchingItOnAddsNoRoute() {
        String[][] beans = new String[2][];
        String[] routes = new String[2];
        String[][] switches = {{}, {ON}};
        for (int i = 0; i < 2; i++) {
            int index = i;
            env.runner(switches[i]).withUserConfiguration(DocumentHubAccountCheckConfiguration.class).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBeansOfType(DocumentHubAccountCheck.class)).hasSize(index);
                beans[index] = context.getBeanDefinitionNames();
                routes[index] = context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods().keySet().stream()
                        .map(Object::toString).sorted().toList().toString();
            });
        }
        assertThat(routes[1]).isEqualTo(routes[0]).contains("/session/login");
        assertThat(beans[1]).hasSize(beans[0].length + 2).contains(beans[0]);
    }

    @Test
    void doesNotExistWithoutDevAiLogin() {
        new ApplicationContextRunner().withPropertyValues(ON)
                .withUserConfiguration(DocumentHubAccountCheckConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(DocumentHubAccountCheck.class));
    }

    private void run(Consumer<DocumentHubAccountCheck> body) {
        env.runner(ON).withUserConfiguration(DocumentHubAccountCheckConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            body.accept(context.getBean(DocumentHubAccountCheck.class));
        });
    }

    /** 정상 계정에서 넘긴 값만 바꾼다. */
    private void status(Map<String, AttributeValue> changes) {
        Map<String, AttributeValue> item = new HashMap<>(Map.of("accountId", s(account.toString()),
                "accountStatus", s("ACTIVE"), "version", n(1), "devAiAccess", s("GRANTED")));
        item.putAll(changes);
        env.db.putItem(PutItemRequest.builder().tableName("acct-status").item(item).build());
    }

    private String token() {
        return issue(env.signingKey, "urn:test:issuer", "test-audience");
    }

    private String issue(byte[] key, String issuer, String audience) {
        return new DevAiJwtAccessTokenIssuer(() -> key, issuer, audience, env.clock).issue(account, LoginEvidence.NONE).value();
    }

    private long now() {
        return env.clock.instant().getEpochSecond();
    }

    private static String ask(DocumentHubAccountCheck check, String token) {
        return answer(check, "{\"authorization\":\"Bearer " + token + "\"}");
    }

    private static String answer(DocumentHubAccountCheck check, String request) {
        var out = new ByteArrayOutputStream();
        try {
            check.answer(new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), out);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
