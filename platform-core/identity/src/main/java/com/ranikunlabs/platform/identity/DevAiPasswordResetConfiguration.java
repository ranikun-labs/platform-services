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
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sesv2.SesV2Client;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Dev AI 비밀번호 재설정 조립(RPL-631). Dev AI 인증이 켜져 있고 재설정 설정값을 쓸 수 있을 때만 Bean이 생긴다.
 * 하루 메일 한도가 없거나 잘못됐으면 기동을 막지 않고 재설정만 닫는다. 이미 쓰고 있는 로그인을 함께 멈추지 않기 위해서다(RPL-673).
 * 테이블, 키, 발신 주소, 최소 응답 시간, O-2는 기존 설정을 그대로 쓴다.
 */
@Configuration(proxyBeanMethods = false)
@Conditional({IdentityStore.DynamoCondition.class, DevAiPasswordResetConfiguration.UsableSettings.class})
@ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({DevAiAuthProperties.class, IdentityAccountStatusProperties.class, DevAiPasswordResetProperties.class})
public class DevAiPasswordResetConfiguration {

    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;

    /** 재설정 설정값을 쓸 수 있는지. 다른 조건과 같이 Bean을 만들기 전에 환경만 보고 정한다. */
    static final class UsableSettings implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return closedReason(context.getEnvironment()).isEmpty();
        }
    }

    /** 재설정을 닫아야 하는 이유. 쓸 수 있으면 비어 있다. 설정 이름만 담고 값은 담지 않는다. */
    public static Optional<String> closedReason(Environment environment) {
        var binder = new Binder(ConfigurationPropertySources.from(((ConfigurableEnvironment) environment).getPropertySources()),
                new PropertySourcesPlaceholdersResolver(environment));
        try {
            long minResponseMillis = binder.bind("platform.identity.dev-ai-auth.verification-min-response-millis", Long.class)
                    .orElse(DevAiAuthProperties.DEFAULT_VERIFICATION_MIN_RESPONSE_MILLIS);
            binder.bindOrCreate("platform.identity.dev-ai-auth.password-reset", DevAiPasswordResetProperties.class)
                    .requireUsable(minResponseMillis);
            return Optional.empty();
        } catch (BindException unreadable) {
            return Optional.of(unreadable.getName() + " is not readable");
        } catch (IllegalStateException unusable) {
            return Optional.of(unusable.getMessage());
        }
    }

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
