package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusLedgerAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCommittedGrantMirror;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

/**
 * DynamoDB 원장 기반 운영자 부여(store=dynamodb 전용, RPL-446 후속). Aurora 원장 없이 같은 DynamoDB 계정 항목에서 부여한다.
 * 신규 시스템이나 테이블은 없다. 기존 account-status 테이블과 identity 테이블(회수 표식·감사)을 쓴다.
 *
 * <p>identity 테이블 이름은 {@code platform.identity.dev-ai-auth.identity-table}을 그대로 쓴다. 비어 있으면 기동을 거부한다.
 * 서비스 런타임에는 켜지지 않는다. 운영자 CLI만 {@code platform.identity.dev-ai-grant.dynamodb-ledger=true}를 설정한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.identity.account-status", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "platform.identity.dev-ai-grant", name = "dynamodb-ledger", havingValue = "true")
@Conditional(IdentityStore.DynamoCondition.class)
public class IdentityAccountStatusDynamoLedgerConfiguration {

    /** Opt-in for the operator grant CLI only. The service runtime (Lambda profile) never sets it, so it gets no grant ledger. */
    public static final String OPT_IN_PROPERTY = "platform.identity.dev-ai-grant.dynamodb-ledger";

    static final String IDENTITY_TABLE_PROPERTY = "platform.identity.dev-ai-auth.identity-table";

    @Bean
    DynamoAccountStatusStoreAdapter dynamoAccountStatusStoreAdapter(
            DynamoDbClient client, IdentityAccountStatusProperties properties, Environment environment) {
        properties.requireCompleteWhenEnabled();
        String identityTable = environment.getProperty(IDENTITY_TABLE_PROPERTY);
        if (identityTable == null || identityTable.isBlank()) {
            throw new IllegalStateException(IDENTITY_TABLE_PROPERTY + " is required for the DynamoDB grant ledger");
        }
        return new DynamoAccountStatusStoreAdapter(client, properties.accountStatusTable(), identityTable, Clock.systemUTC());
    }

    @Bean
    AccountStatusLedgerPort accountStatusLedgerPort(DynamoAccountStatusStoreAdapter store) {
        return new DynamoAccountStatusLedgerAdapter(store, Clock.systemUTC());
    }

    @Bean
    AccountStatusCommandService accountStatusCommandService(
            DynamoAccountStatusStoreAdapter store, IdentityAccountStatusProperties properties) {
        return new AccountStatusCommandService(store, Clock.systemUTC(), properties.clockSkewSeconds());
    }

    @Bean
    DevAiAccessService devAiAccessService(
            AccountStatusMirrorPort mirror,
            AccountStatusLedgerPort ledger,
            IdentityAccountStatusProperties properties
    ) {
        properties.requireCompleteWhenEnabled();
        return new DevAiAccessService(
                ledger, new DynamoCommittedGrantMirror(mirror), Clock.systemUTC(),
                properties.clockSkewSeconds(), new Slf4jDevAiAuditAdapter());
    }

    /**
     * 차단·정지 시 세션 폐기(RPL-563). 일반 경로 플래그가 켜져 {@link TokenSessionPort}가 DynamoDB 구현으로 있을 때만 만든다.
     * 차단 서비스는 계정 상태 기록 뒤 같은 포트로 refresh 세션을 지운다. Aurora(JPA) 구성은 쓰지 않는다.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "platform.identity.general-path", name = "enabled", havingValue = "true")
    static class TransitionConfiguration {

        @Bean
        AccountStatusTransitionService accountStatusTransitionService(
                AccountStatusMirrorPort mirror,
                DynamoAccountStatusStoreAdapter store,
                TokenSessionPort tokenSessions,
                IdentityAccountStatusProperties properties
        ) {
            properties.requireCompleteWhenEnabled();
            // 이 서비스 전용 원장: DynamoDB 저장소에서는 미러 쓰기가 곧 커밋이므로 전이 기록을 받아들이되 쓰지 않는다.
            return new AccountStatusTransitionService(
                    new DynamoAccountStatusLedgerAdapter(store, Clock.systemUTC(), true), mirror, tokenSessions, Clock.systemUTC(), properties.clockSkewSeconds());
        }
    }
}
