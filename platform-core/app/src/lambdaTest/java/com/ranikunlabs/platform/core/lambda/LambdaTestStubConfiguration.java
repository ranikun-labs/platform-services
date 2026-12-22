package com.ranikunlabs.platform.core.lambda;

import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.nio.charset.StandardCharsets;

/**
 * Lambda 테스트 컨텍스트에서만 올라가는 대역 Bean. 실제 DynamoDB·Secrets Manager 대신 쓴다.
 * 테스트 소스셋(lambdaTest) 클래스라 운영 jar·Lambda zip에는 들어가지 않는다.
 */
@Configuration(proxyBeanMethods = false)
class LambdaTestStubConfiguration {

    @Bean
    @Primary
    DynamoDbClient lambdaTestDynamoDbClient() {
        return LambdaRateLimitProbe.fakeDynamoDbClient();
    }

    /** 비밀값은 테스트 전용 자리값이다. 식별자마다 달라서 서명·이메일 키 구분 검사(requireDistinct)를 통과한다. */
    @Bean
    LazySecretKeyProvider.SecretFetcher lambdaTestSecretFetcher() {
        return secretId -> (secretId + "_lambda_test_placeholder_key_material")
                .getBytes(StandardCharsets.UTF_8);
    }
}
