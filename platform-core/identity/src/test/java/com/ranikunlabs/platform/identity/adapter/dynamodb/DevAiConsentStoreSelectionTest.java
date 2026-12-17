package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiConsentTokenStoreConfiguration;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Map;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** auth.enabled(Redis 어댑터)와 store=dynamodb + dev-ai-auth를 함께 켜도 동의 토큰 포트가 모호해지지 않고 DynamoDB 쪽이 이긴다(N2). */
class DevAiConsentStoreSelectionTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(DevAiConsentTokenStoreConfiguration.class)
                .withBean(DynamoDbClient.class, () -> new InMemoryDynamoDb(Map.of("identity", List.of("pk", "sk"))))
                .withBean(Clock.class, Clock::systemUTC)
                .withPropertyValues(
                        "platform.identity.store=dynamodb",
                        "platform.identity.dev-ai-auth.enabled=true",
                        "platform.identity.dev-ai-auth.identity-table=identity");
    }

    @Test
    void whenAnotherPortImplementationExistsTheDynamoAdapterIsTheSingleChoice() {
        runner()
                .withBean("redisLikeTokens", ConsentConfirmTokenPort.class, () -> ConsentConfirmTokenPort.DENY_ALL)
                .withBean("redisLikeIssuer", ConsentConfirmTokenIssuePort.class, () -> ConsentConfirmTokenIssuePort.DENY_ALL)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeanProvider(ConsentConfirmTokenPort.class).getIfAvailable())
                            .isInstanceOf(DynamoConsentConfirmTokenAdapter.class);
                    assertThat(context.getBeanProvider(ConsentConfirmTokenIssuePort.class).getIfAvailable())
                            .isInstanceOf(DynamoConsentConfirmTokenAdapter.class);
                });
    }

    @Test
    void withoutTheFeatureNoDynamoAdapterExists() {
        runner().withPropertyValues("platform.identity.dev-ai-auth.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(DynamoConsentConfirmTokenAdapter.class));
    }
}
