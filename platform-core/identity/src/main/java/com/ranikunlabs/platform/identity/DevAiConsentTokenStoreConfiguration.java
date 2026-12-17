package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoConsentConfirmTokenAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

/**
 * G4 동의 확정 토큰 저장소(store=dynamodb, Dev AI 인증 기능이 켜졌을 때만). {@link IdentityAccountStatusConfiguration}이
 * ObjectProvider로 두 포트를 받아 쓴다. 이 Bean이 없으면 핸드오프는 전부 거부(deny-all)로 남는다. JPA/Redis 경로의
 * Redis 어댑터는 건드리지 않는다. 계약 부록 발효 전 Draft이며 기본 꺼짐이다.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(DevAiAuthProperties.class)
public class DevAiConsentTokenStoreConfiguration {

    /**
     * @Primary: auth.enabled(Redis)와 함께 켜져 포트 구현이 둘이 돼도 store=dynamodb + dev-ai-auth 쪽이 명시적으로 이긴다
     * (계약: 정본 저장소는 DynamoDB identity 표, Redis는 쓰지 않는다). 둘 중 임의 선택이나 기동 중 모호성 오류가 나지 않게 한다.
     */
    @Bean
    @org.springframework.context.annotation.Primary
    DynamoConsentConfirmTokenAdapter devAiConsentConfirmTokens(
            DevAiAuthProperties properties, DynamoDbClient dynamo, ObjectProvider<Clock> clockProvider) {
        return new DynamoConsentConfirmTokenAdapter(dynamo, properties.identityTable(), clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
