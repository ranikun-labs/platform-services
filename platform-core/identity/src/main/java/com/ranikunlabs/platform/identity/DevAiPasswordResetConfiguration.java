package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.devai.BcryptPasswordHashAdapter;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiEnvironmentGuard;
import com.ranikunlabs.platform.identity.adapter.devai.DevPasswordResetMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.HmacPasswordResetCodeHasher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.devai.SecretsManagerSecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.SesPasswordResetMailer;
import com.ranikunlabs.platform.identity.adapter.devai.VerificationMailFormat;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoPasswordResetStore;
import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetMailer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sesv2.SesV2Client;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * Dev AI 비밀번호 재설정 조립(RPL-631). Dev AI 인증이 켜져 있고 재설정 스위치도 켜졌을 때만 Bean이 생긴다.
 * 테이블, 키, 발신 주소, 최소 응답 시간, O-2는 기존 설정을 그대로 쓴다.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = {"enabled", "password-reset.enabled"}, havingValue = "true")
@EnableConfigurationProperties({DevAiAuthProperties.class, IdentityAccountStatusProperties.class, DevAiPasswordResetProperties.class})
public class DevAiPasswordResetConfiguration {

    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;

    @Bean
    PasswordResetMailer passwordResetMailer(DevAiAuthProperties auth, DevAiPasswordResetProperties reset, Environment environment,
                                            ObjectProvider<SesV2Client> ses) {
        if ("dev".equals(auth.sender())) {
            DevAiEnvironmentGuard.requireDevOnly(auth.environment(), List.of(environment.getActiveProfiles()), environment);
            return new DevPasswordResetMailbox();
        }
        return new SesPasswordResetMailer(() -> ses.getIfAvailable(SesV2Client::create), auth.sesFromAddress(),
                Duration.ofMillis(reset.mailTimeoutMillis()), VerificationMailFormat.of(auth.verificationMail()));
    }

    @Bean
    DevAiPasswordResetService devAiPasswordResetService(
            DevAiAuthProperties auth, IdentityAccountStatusProperties accountStatus, DevAiPasswordResetProperties reset,
            DynamoDbClient dynamo, PasswordEncoder passwordEncoder, PasswordResetMailer mailer,
            ObjectProvider<Clock> clocks, ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetchers,
            ObjectProvider<ResponseTimeFloor.Timing> timings) {
        auth.requireCompleteWhenEnabled();
        accountStatus.requireCompleteWhenEnabled();
        reset.requireUsable(auth.verificationMinResponseMillis());
        var emailKeys = LazySecretKeyProvider.forEmailIndex(auth.emailKeySecretId(), auth.emailKeyId(),
                fetchers.getIfAvailable(SecretsManagerSecretFetcher::new));
        var keyer = new HmacEmailIndexKeyer(emailKeys);
        return new DevAiPasswordResetService(
                new DynamoPasswordResetStore(dynamo, auth.identityTable(), accountStatus.accountStatusTable(), keyer,
                        accountStatus.clockSkewSeconds(), CONFLICT_RETRY_DELAY_MILLIS),
                new HmacPasswordResetCodeHasher(keyer), new BcryptPasswordHashAdapter(passwordEncoder), mailer,
                clocks.getIfAvailable(Clock::systemUTC),
                new ResponseTimeFloor(auth.verificationMinResponseMillis(), timings.getIfAvailable(ResponseTimeFloor.Timing::system)),
                reset.dailyMailLimit());
    }
}
