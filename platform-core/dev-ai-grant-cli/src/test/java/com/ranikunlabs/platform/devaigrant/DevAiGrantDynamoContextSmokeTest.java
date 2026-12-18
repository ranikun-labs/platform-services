package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusLedgerAdapter;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DynamoDB 모드 컨텍스트 확인. Aurora·Postgres가 필요 없고, DynamoDB는 닫힌 로컬 포트로 가리켜 AWS를 호출하지 않는다.
 * 확인: 원장이 DynamoDB 구현이고, DataSource 빈이 없으며, 운영자 부여 서비스 빈이 만들어진다.
 */
class DevAiGrantDynamoContextSmokeTest {

    @Test
    void dynamoModeWiresTheDynamoLedgerWithoutAnyDataSource() {
        String[] settings = java.util.stream.Stream.concat(
                java.util.Arrays.stream(SpringGrantExecutor.trustedProperties(StoreMode.DYNAMODB)),
                java.util.stream.Stream.of(
                        "platform.identity.account-status.region=ap-northeast-2",
                        "platform.identity.account-status.account-status-table=smoke-account-status",
                        "platform.identity.account-status.handoff-table=smoke-handoff",
                        "platform.identity.account-status.clock-skew-seconds=30",
                        "platform.identity.account-status.endpoint-override=http://127.0.0.1:1",
                        "platform.identity.dev-ai-auth.identity-table=smoke-identity",
                        "platform.identity.redis-host=localhost",
                        "platform.identity.redis-port=6379",
                        "platform.identity.redis-key-prefix=smoke:identity:"))
                .toArray(String[]::new);
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .properties(settings)
                .run()) {
            assertThat(context.getBean(AccountStatusLedgerPort.class)).isInstanceOf(DynamoAccountStatusLedgerAdapter.class);
            assertThat(context.getBean(DevAiAccessService.class)).isNotNull();
            assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        }
    }
}
