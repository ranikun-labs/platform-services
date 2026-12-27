package com.ranikunlabs.platform.executionunit.documenthub;

import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambda.LambdaClient;

/**
 * 문서 허브 Lambda 시험에서만 올라가는 가짜 AWS 클라이언트. 실제 DynamoDB와 Identity 호출은 나가지 않는다.
 * 두 대역은 같은 JVM의 시험이 직접 응답을 정하도록 정적 필드로 둔다. lambdaTest 소스셋이라 운영 jar나 zip에는 없다.
 */
@Configuration(proxyBeanMethods = false)
class DocumentHubLambdaTestStubConfiguration {

    static final DynamoDbClient DYNAMO = Mockito.mock(DynamoDbClient.class);
    static final LambdaClient IDENTITY = Mockito.mock(LambdaClient.class);

    @Bean
    @Primary
    DynamoDbClient documentHubLambdaTestDynamoDbClient() {
        return DYNAMO;
    }

    @Bean
    @Primary
    LambdaClient documentHubLambdaTestLambdaClient() {
        return IDENTITY;
    }
}
