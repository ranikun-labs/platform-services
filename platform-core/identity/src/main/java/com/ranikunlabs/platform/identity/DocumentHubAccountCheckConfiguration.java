package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.accountcheck.DocumentHubAccountCheck;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessCheck;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRevokePendingAdapter;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

/**
 * 문서 허브의 본인 확인을 조립한다. 기본은 꺼져 있고 Bean이 없다. Dev AI 로그인이 켜져 있고
 * {@code platform.identity.document-hub-account-check.enabled=true}일 때만 생긴다.
 * HTTP 경로는 등록하지 않는다. 서명 키는 다른 경로처럼 처음 확인할 때 읽는다(SnapStart).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBean(DevAiAuthConfiguration.DevAiAuthServices.class)
@ConditionalOnProperty(name = "platform.identity.document-hub-account-check.enabled", havingValue = "true")
public class DocumentHubAccountCheckConfiguration {

    @Bean
    DocumentHubAccountCheck documentHubAccountCheck(
            DevAiAuthProperties properties, DevAiAuthConfiguration.DevAiAuthServices services,
            AccountStatusMirrorPort accountStatus, DynamoDbClient dynamo, ObjectProvider<Clock> clockProvider) {
        var verifier = new DevAiAccessTokenVerifier(services.signingKeys(), properties.issuer(), properties.audience(),
                clockProvider.getIfAvailable(Clock::systemUTC), properties.tokenClockSkewSeconds());
        return new DocumentHubAccountCheck(new DevAiAccessCheck(verifier, accountStatus,
                new DynamoRevokePendingAdapter(dynamo, properties.identityTable())));
    }
}
