package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.devai.DevConnectCodeMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.HmacConnectCodeHasher;
import com.ranikunlabs.platform.identity.adapter.devai.SesConnectCodeMailer;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoConnectCodeStore;
import com.ranikunlabs.platform.identity.application.devai.DevAiConnectCodeService;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeMailer;
import com.ranikunlabs.platform.identity.adapter.devai.BcryptPasswordHashAdapter;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiEnvironmentGuard;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.adapter.devai.DevVerificationMailbox;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.devai.SecretsManagerSecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.SesVerificationCodeSender;
import com.ranikunlabs.platform.identity.adapter.devai.VerificationMailFormat;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoDevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoDevAiAccountDirectory;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoEmailSendQuota;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoEmailVerificationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusMirrorAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRevokePendingAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoGoogleAccountAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoGoogleSignupPendingAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoTermsConsent;
import com.ranikunlabs.platform.identity.adapter.devai.DevAiDisconnectAccessIssuer;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoOAuthStateAdapter;
import com.ranikunlabs.platform.identity.adapter.devai.GoogleTokenClient;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiEntitlementService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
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
 * Dev AI 인증 API 조립(RPL-446 Draft). {@code platform.identity.store=dynamodb}이고
 * {@code platform.identity.dev-ai-auth.enabled=true}일 때만 Bean이 생긴다. 꺼져 있으면 Bean도 엔드포인트도 없다.
 *
 * <p>포트 구현(저장소 어댑터)은 Bean으로 노출하지 않고 이 안에서만 조립한다. 다른 조립(슬라이스 배선)과 같은 포트 Bean이
 * 겹치지 않게 하려는 것이다. 이 계약은 발효 전이라 병합·활성화 금지다(계약 부록 J 머리).
 *
 * <p>Secret 조회는 {@link LazySecretKeyProvider.SecretFetcher} Bean이 있으면 그것을, 없으면 Secrets Manager 골격(항상 실패)을
 * 쓴다. 키 값은 기동 때 읽지 않고 처음 사용할 때 읽는다.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = "enabled", havingValue = "true")
@EnableConfigurationProperties({DevAiAuthProperties.class, IdentityAccountStatusProperties.class, DevAiIpRateLimitProperties.class})
public class DevAiAuthConfiguration {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DevAiAuthConfiguration.class);

    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;

    /** 한 번에 만드는 Dev AI 서비스 묶음. DEV 우편함은 여기에 싣지 않고 sender=dev일 때만 별도 Bean으로 둔다. */
    public record DevAiAuthServices(
            DevAiSignupService signup,
            DevAiEmailVerificationService verification,
            DevAiSessionService session,
            com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider signingKeys) {
    }

    /** sender=dev일 때만 생긴다. DEV 전용 가드를 통과하지 못하면 기동에 실패한다. */
    @Bean
    @ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = "sender", havingValue = "dev")
    DevVerificationMailbox devVerificationMailbox(DevAiAuthProperties properties, Environment environment) {
        DevAiEnvironmentGuard.requireDevOnly(properties.environment(), List.of(environment.getActiveProfiles()), environment);
        return new DevVerificationMailbox();
    }

    /**
     * 가입 안내 메일의 제한 시간은 최소 응답 시간 안에서 끝나야 한다. 비밀번호 재설정과 같은 규칙(메일 제한 < 최소 응답 - 500)이다.
     * 가입이 꺼져 있으면 안내 메일을 보내지 않으므로 기동을 막지 않는다(RPL-621).
     */
    static void requireSignupNoticeUsable(long minResponseMillis) {
        if (SesVerificationCodeSender.NOTICE_SEND_TIMEOUT_MILLIS >= minResponseMillis - DevAiPasswordResetProperties.PROCESSING_MARGIN_MILLIS) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.verification-min-response-millis must be at least "
                    + (SesVerificationCodeSender.NOTICE_SEND_TIMEOUT_MILLIS + DevAiPasswordResetProperties.PROCESSING_MARGIN_MILLIS + 1)
                    + " while signup is enabled (signup notice timeout plus " + DevAiPasswordResetProperties.PROCESSING_MARGIN_MILLIS
                    + " ms for processing)");
        }
    }

    @Bean
    DevAiAuthServices devAiAuthServices(
            DevAiAuthProperties properties,
            IdentityAccountStatusProperties accountStatus,
            DynamoDbClient dynamo,
            PasswordEncoder passwordEncoder,
            ObjectProvider<DevVerificationMailbox> mailboxProvider,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider,
            ObjectProvider<SesV2Client> sesProvider,
            ObjectProvider<com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor.Timing> timingProvider,
            @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin,
            @Value("${PLATFORM_IDENTITY_DEVAIAUTH_EMAILLOGIN_ENABLED:false}") boolean emailLoginEnabled,
            DevAiEmailSignupSwitch emailSignup
    ) {
        properties.requireCompleteWhenEnabled();
        accountStatus.requireCompleteWhenEnabled();
        // 이메일 로그인 스위치가 적용된 값을 기동 로그 한 줄로 남긴다(켜짐·꺼짐만, 이메일이나 설정 비밀은 쓰지 않는다).
        LOG.info("dev-ai email login applied: {}", emailLoginEnabled ? "on" : "off");
        if (properties.signupEnabled()) {
            requireSignupNoticeUsable(properties.verificationMinResponseMillis());
        }
        // 빈 값이나 이름 오타면 기본 true로 남는다. 적용된 값을 기동 로그 한 줄로 남긴다(비밀값 없음).
        LOG.info("dev-ai signup switch applied: signupEnabled={}", properties.signupEnabled());
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        TermsCatalog terms = TermsCatalog.parse(properties.terms(), properties.privacyNoticeVersion());
        if (terms.isEmpty()) {
            LOG.warn("dev-ai signup is closed: no terms version is configured");
        }
        String identity = properties.identityTable();
        String statusTable = accountStatus.accountStatusTable();

        // 키 값은 여기서 읽지 않는다. 처음 사용할 때 가져온다(SnapStart init 단계 고정 방지).
        LazySecretKeyProvider.SecretFetcher secrets = fetcherProvider.getIfAvailable(SecretsManagerSecretFetcher::new);
        var signingKeys = LazySecretKeyProvider.forSigning(properties.signingSecretId(), secrets);
        var emailKeys = LazySecretKeyProvider.forEmailIndex(properties.emailKeySecretId(), properties.emailKeyId(), secrets);
        LazySecretKeyProvider.requireDistinct(signingKeys, emailKeys);
        var hmac = new HmacEmailIndexKeyer(emailKeys);

        var statusStore = new DynamoAccountStatusStoreAdapter(dynamo, statusTable, identity, clock);
        // 판정은 읽기만 한다. Open Beta 자격은 인증 완료·Google 신규 가입의 Transact가 쓴다(RPL-446). 부여 표식(GRANT_PENDING#)은 더 이상 쓰이지 않는다.
        var entitlement = new DevAiEntitlementService(statusStore);

        VerificationCodeSender sender;
        DevVerificationMailbox mailbox = "dev".equals(properties.sender()) ? mailboxProvider.getObject() : null;
        if (mailbox != null) {
            sender = mailbox;
        } else {
            // sender=ses: 클라이언트 Bean이 있으면 그것을(시험·특수 설정), 없으면 기본 SesV2Client를 쓴다.
            // 기본 클라이언트의 지역·자격증명은 실행 환경(Lambda)에서 SDK가 찾는다. 발송 때까지 값을 설정에 두지 않는다.
            // 메일 모양은 이름 오타면 기본(글자)으로 남는다. 적용된 모양을 기동 로그 한 줄로 남긴다.
            var mailFormat = VerificationMailFormat.of(properties.verificationMail());
            LOG.info("dev-ai verification mail format applied: {}", mailFormat);
            sender = new SesVerificationCodeSender(() -> sesProvider.getIfAvailable(SesVerificationCodeSender::createClient),
                    properties.sesFromAddress(), mailFormat, feOrigin, emailSignup.enabled());
        }

        var registration = new DynamoAccountRegistrationAdapter(dynamo, identity, statusTable, clock,
                Duration.ofSeconds(properties.pendingWindowSeconds()), CONFLICT_RETRY_DELAY_MILLIS, hmac);
        var floor = new com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor(
                properties.verificationMinResponseMillis(),
                timingProvider.getIfAvailable(com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor.Timing::system));
        // 주소로 메일을 보내는 두 경로(인증 코드, 가입 안내)가 같은 하루 한도를 쓴다.
        var sendQuota = new DynamoEmailSendQuota(dynamo, identity, hmac, clock, properties.emailSendDailyLimit());
        var signup = new DevAiSignupService(registration, new BcryptPasswordHashAdapter(passwordEncoder), sender, terms, clock,
                DynamoEmailSendQuota.signupNotice(dynamo, identity, hmac, clock, sendQuota), floor);
        var verification = new DevAiEmailVerificationService(
                new DynamoDevAiAccountDirectory(dynamo, identity, hmac), statusStore,
                new DynamoEmailVerificationAdapter(dynamo, identity, statusTable, clock, hmac),
                sendQuota, hmac, sender, clock,
                new DevAiEmailVerificationService.Settings(
                        properties.codeTtlSeconds(), properties.maxAttempts(), properties.resendCooldownSeconds(),
                        properties.attemptLockoutSeconds()),
                floor);

        var session = new DevAiSessionService(
                new DynamoCredentialAdapter(dynamo, identity, passwordEncoder, clock,
                        properties.loginFailureLimit(), properties.loginLockoutSeconds(), emailKeys, hmac), entitlement,
                new DynamoRefreshTokenAdapter(dynamo, identity, statusTable, clock, CONFLICT_RETRY_DELAY_MILLIS),
                new DevAiJwtAccessTokenIssuer(signingKeys, properties.issuer(), properties.audience(), clock),
                new DynamoDevAiAccountDirectory(dynamo, identity, hmac), clock, floor, emailLoginEnabled);
        return new DevAiAuthServices(signup, verification, session, signingKeys);
    }

    /** 이메일 가입 스위치(RPL-673). 이메일 로그인 설정은 읽기만 한다. 적용된 값을 기동 로그 한 줄로 남긴다. */
    @Bean
    DevAiEmailSignupSwitch devAiEmailSignupSwitch(
            @Value("${" + DevAiEmailSignupSwitch.SIGNUP + ":false}") boolean emailSignup,
            @Value("${" + DevAiEmailSignupSwitch.LOGIN + ":false}") boolean emailLogin) {
        var applied = DevAiEmailSignupSwitch.of(emailSignup, emailLogin);
        LOG.info("dev-ai email signup applied: {}", applied.enabled() ? "on" : "off");
        return applied;
    }

    /**
     * Dev AI IP 단위 제한 저장소(RPL-450). 기존 identity 테이블을 쓰고, 주소 HMAC 키는 이메일 키 Secret을 재사용한다(도메인 접두로 분리).
     * 제한이 꺼져 있으면 항상 허용한다. 이 경우 Secret을 읽지 않는다.
     */
    @Bean
    DevAiIpRateLimiter devAiIpRateLimiter(DevAiAuthProperties properties, DevAiIpRateLimitProperties rateLimit,
                                          DynamoDbClient dynamo, ObjectProvider<Clock> clockProvider,
                                          ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider) {
        if (!rateLimit.enabled()) {
            return DevAiIpRateLimiter.ALLOW_ALL;
        }
        LazySecretKeyProvider.SecretFetcher secrets = fetcherProvider.getIfAvailable(SecretsManagerSecretFetcher::new);
        var keys = LazySecretKeyProvider.forEmailIndex(properties.emailKeySecretId(), properties.emailKeyId(), secrets);
        return new DynamoDevAiIpRateLimiter(dynamo, properties.identityTable(), clockProvider.getIfAvailable(Clock::systemUTC), keys);
    }

    /**
     * Google 로그인 조립(RPL-557). 기능 플래그가 꺼져 있으면 Bean이 없고, 그러면 Google 경로도 없다(404).
     * 값은 환경 변수 이름 그대로 읽는다. client secret은 Secret ID로만 받고 값은 처음 사용할 때 가져온다.
     */
    @Bean
    @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    GoogleSignupService googleSignupService(
            DevAiAuthServices services, DevAiAuthProperties properties, IdentityAccountStatusProperties accountStatus, DynamoDbClient dynamo,
            ObjectProvider<Clock> clockProvider, ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider,
            @Value("${PLATFORM_IDENTITY_DEVAIAUTH_DISCONNECTAUDIENCE:}") String disconnectAudience
    ) {
        TermsCatalog terms = TermsCatalog.parse(properties.terms(), properties.privacyNoticeVersion());
        if (terms.isEmpty()) {
            throw new IllegalStateException("Google login is enabled but terms and privacy-notice-version are missing");
        }
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        String identity = properties.identityTable();
        String statusTable = accountStatus.accountStatusTable();
        var hmac = googleEmailKeyer(properties, fetcherProvider);
        return new GoogleSignupService(
                new DynamoGoogleSignupPendingAdapter(dynamo, identity, statusTable, CONFLICT_RETRY_DELAY_MILLIS),
                new DynamoGoogleAccountAdapter(dynamo, identity, statusTable, clock, hmac, CONFLICT_RETRY_DELAY_MILLIS, properties.signupEnabled()),
                new DynamoTermsConsent(dynamo, identity), terms,
                new DynamoAccountStatusMirrorAdapter(dynamo, statusTable, clock), new DynamoRevokePendingAdapter(dynamo, identity),
                new DynamoDevAiAccountDirectory(dynamo, identity, hmac), services.session(),
                new DevAiDisconnectAccessIssuer(services.signingKeys(), properties.issuer(), disconnectAudience, properties.audience(), clock),
                clock);
    }

    private static final String CONNECT_CODE_ON =
            "${platform.identity.dev-ai.consent-confirm.enabled:false} and ${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}";
    /** 메일 발송이 요청을 붙잡는 상한(재시도 포함). */
    private static final Duration CONNECT_MAIL_TIMEOUT = Duration.ofSeconds(5);

    /** sender=dev일 때만 생긴다. DEV 전용 가드를 통과하지 못하면 기동에 실패한다. */
    @Bean
    @ConditionalOnProperty(prefix = "platform.identity.dev-ai-auth", name = "sender", havingValue = "dev")
    @ConditionalOnExpression(CONNECT_CODE_ON)
    DevConnectCodeMailbox devConnectCodeMailbox(DevAiAuthProperties properties, Environment environment) {
        DevAiEnvironmentGuard.requireDevOnly(properties.environment(), List.of(environment.getActiveProfiles()), environment);
        return new DevConnectCodeMailbox();
    }

    /** Google 로그인 이용자의 연결 확인(부록 M.7). 동의 경로와 Google 로그인이 모두 켜졌을 때만 있다. */
    @Bean
    @ConditionalOnExpression(CONNECT_CODE_ON)
    DevAiConnectCodeService devAiConnectCodeService(
            DevAiAuthProperties properties, DynamoDbClient dynamo, ObjectProvider<DevConnectCodeMailbox> mailbox,
            ObjectProvider<Clock> clockProvider, ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider,
            ObjectProvider<SesV2Client> sesProvider
    ) {
        var hmac = googleEmailKeyer(properties, fetcherProvider);
        ConnectCodeMailer mailer = "dev".equals(properties.sender()) ? mailbox.getObject()
                : new SesConnectCodeMailer(() -> sesProvider.getIfAvailable(SesV2Client::create), properties.sesFromAddress(), CONNECT_MAIL_TIMEOUT,
                        VerificationMailFormat.of(properties.verificationMail()));
        return new DevAiConnectCodeService(
                new DynamoConnectCodeStore(dynamo, properties.identityTable(), hmac, CONFLICT_RETRY_DELAY_MILLIS),
                new HmacConnectCodeHasher(hmac), mailer, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    private static HmacEmailIndexKeyer googleEmailKeyer(DevAiAuthProperties properties,
                                                        ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider) {
        return new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex(properties.emailKeySecretId(), properties.emailKeyId(),
                fetcherProvider.getIfAvailable(SecretsManagerSecretFetcher::new)));
    }

    @Bean
    @ConditionalOnExpression("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_ENABLED:false}")
    GoogleOidcLoginService googleOidcLoginService(
            DevAiAuthServices services,
            GoogleSignupService googleSignup,
            DevAiAuthProperties properties,
            IdentityAccountStatusProperties accountStatus,
            DynamoDbClient dynamo,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetcherProvider,
            @Value("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTID:}") String googleClientId,
            @Value("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_CLIENTSECRETID:}") String googleClientSecretId,
            @Value("${PLATFORM_IDENTITY_DEVAIAUTH_GOOGLE_REDIRECTURI:}") String googleRedirectUri,
            @Value("${platform.identity.dev-ai.fe-origin:}") String feOrigin
    ) {
        if (googleClientId.isBlank() || googleClientSecretId.isBlank() || googleRedirectUri.isBlank()
                || feOrigin.isBlank() || feOrigin.contains("*")) {
            throw new IllegalStateException("Google login is enabled but its client id, secret id, redirect URI, or fe-origin is missing");
        }
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        String identity = properties.identityTable();
        LazySecretKeyProvider.SecretFetcher secrets = fetcherProvider.getIfAvailable(SecretsManagerSecretFetcher::new);
        Supplier<String> clientSecret = () -> new String(secrets.fetch(googleClientSecretId), StandardCharsets.UTF_8);
        return new GoogleOidcLoginService(
                new DynamoOAuthStateAdapter(dynamo, identity),
                GoogleTokenClient.create(googleClientId, clientSecret),
                new DynamoGoogleAccountAdapter(dynamo, identity, accountStatus.accountStatusTable(), clock,
                        googleEmailKeyer(properties, fetcherProvider), CONFLICT_RETRY_DELAY_MILLIS, properties.signupEnabled()),
                services.session(), googleSignup, clock, googleClientId, googleRedirectUri, properties.tokenClockSkewSeconds());
    }
}
