package com.ranikunlabs.platform.executionunit.documenthub;

import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambda.LambdaClient;

/**
 * 문서 허브 Lambda 시험에서만 올라가는 가짜 AWS 클라이언트. 실제 DynamoDB와 Identity 호출은 나가지 않는다.
 * lambdaTest 소스셋이라 운영 jar나 Lambda zip에는 들어가지 않는다.
 */
@Configuration(proxyBeanMethods = false)
class DocumentHubLambdaTestStubConfiguration {

    @Bean
    @Primary
    DynamoDbClient documentHubLambdaTestDynamoDbClient() {
        return Mockito.mock(DynamoDbClient.class);
    }

    @Bean
    @Primary
    LambdaClient documentHubLambdaTestLambdaClient() {
        return Mockito.mock(LambdaClient.class);
    }
}
