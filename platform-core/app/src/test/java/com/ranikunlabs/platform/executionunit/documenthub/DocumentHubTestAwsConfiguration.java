package com.ranikunlabs.platform.executionunit.documenthub;

import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambda.LambdaClient;

/**
 * 시험 전용 가짜 AWS 클라이언트. 같은 패키지에 있어 실행 단위의 컴포넌트 스캔에 함께 올라가며, 운영 jar에는 들어가지 않는다.
 * 실제 호출이 나가지 않도록 두 클라이언트 모두 Mockito 대역이다. 응답은 각 시험이 정한다.
 */
@Configuration(proxyBeanMethods = false)
class DocumentHubTestAwsConfiguration {

    @Bean
    @Primary
    DynamoDbClient documentHubTestDynamoDbClient() {
        return Mockito.mock(DynamoDbClient.class);
    }

    @Bean
    @Primary
    LambdaClient documentHubTestLambdaClient() {
        return Mockito.mock(LambdaClient.class);
    }
}
