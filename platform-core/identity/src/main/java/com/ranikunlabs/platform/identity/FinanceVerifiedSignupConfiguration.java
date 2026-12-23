package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness;
import com.ranikunlabs.platform.identity.adapter.devai.BcryptPasswordHashAdapter;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoDevAiAccountDirectory;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoEmailSendQuota;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoEmailVerificationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoFinanceEntitlementGrantAdapter;
import com.ranikunlabs.platform.identity.application.FinanceVerifiedSignupService;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceEntitlementGrantPort;
import com.ranikunlabs.platform.identity.application.port.FinanceRevocationHistoryPort;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

/**
 * DynamoDB 저장소의 Finance 가입과 자격 부여 조립(RPL-564). 기본은 꺼짐이고 HTTP 경로를 만들지 않는다.
 *
 * <p>일반 경로 포트와 Dev AI의 이메일 인증 구현·설정을 재사용한다. store=dynamodb와 일반 경로가 아니거나, DEV 표식·필수 설정·
 * 발송 구현({@link VerificationCodeSender} Bean)이 없으면 기동에 실패한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "platform.identity.finance-reference.verified-signup.enabled", havingValue = "true")
class FinanceVerifiedSignupConfiguration {

    private static final String DEV_AI = "platform.identity.dev-ai-auth.";
    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;

    @Bean
    FinanceVerifiedSignupService financeVerifiedSignupService(
            IdentityDynamoStoreReadiness readiness, CommonAccountRegistrationPort registration, CredentialPort credentials,
            PasswordEncoder passwordEncoder, EmailIndexKeyProvider emailKeys, VerificationCodeSender sender,
            DynamoDbClient dynamo, IdentityAccountStatusProperties accountStatus,
            ObjectProvider<ResponseTimeFloor.Timing> timing, Environment environment) {
        FinanceReferenceConfigurationGuard.requireDevEnvironment(environment);
        String identity = IdentityDynamoStoreConfiguration.requiredProperty(environment, IdentityDynamoStoreConfiguration.IDENTITY_TABLE);
        String status = accountStatus.accountStatusTable();
        Clock clock = Clock.systemUTC();
        var hmac = new HmacEmailIndexKeyer(emailKeys);
        var settings = new DevAiEmailVerificationService.Settings(
                required(environment, "code-ttl-seconds"),
                Math.toIntExact(required(environment, "max-attempts")),
                required(environment, "resend-cooldown-seconds"),
                environment.getProperty(DEV_AI + "attempt-lockout-seconds", Long.class,
                        DevAiAuthProperties.DEFAULT_ATTEMPT_LOCKOUT_SECONDS));
        var floor = new ResponseTimeFloor(
                FinanceReferenceStoreConfiguration.failureMinResponseMillis(environment),
                timing.getIfAvailable(ResponseTimeFloor.Timing::system));
        var verification = new DevAiEmailVerificationService(
                new DynamoDevAiAccountDirectory(dynamo, identity, hmac),
                new DynamoAccountStatusStoreAdapter(dynamo, status, identity, clock),
                new DynamoEmailVerificationAdapter(dynamo, identity, status, clock, hmac, false),
                new DynamoEmailSendQuota(dynamo, identity, hmac, clock,
                        environment.getProperty(DEV_AI + "email-send-daily-limit", Integer.class, EmailSendQuota.DEFAULT_LIMIT)),
                hmac, sender, clock, settings, floor,
                FinanceVerifiedSignupService::loginId);
        return new FinanceVerifiedSignupService(
                registration, new BcryptPasswordHashAdapter(passwordEncoder), credentials, verification, floor);
    }

    /** 회수 이력을 확인하는 구현이 없으면 확인하지 못한 것으로 보고 모든 부여를 거부한다. */
    @Bean
    FinanceEntitlementGrantPort financeEntitlementGrantPort(
            IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo, IdentityAccountStatusProperties accountStatus,
            ObjectProvider<FinanceRevocationHistoryPort> history, Environment environment) {
        return new DynamoFinanceEntitlementGrantAdapter(dynamo,
                IdentityDynamoStoreConfiguration.requiredProperty(environment, IdentityDynamoStoreConfiguration.IDENTITY_TABLE),
                accountStatus.accountStatusTable(),
                history.getIfAvailable(() -> account -> FinanceRevocationHistoryPort.Result.UNCONFIRMED),
                Clock.systemUTC(), CONFLICT_RETRY_DELAY_MILLIS);
    }

    private static long required(Environment environment, String name) {
        Long value = environment.getProperty(DEV_AI + name, Long.class);
        if (value == null || value < 1) {
            throw new IllegalStateException("Finance verified signup requires " + DEV_AI + name + " (a positive number)");
        }
        return value;
    }
}
