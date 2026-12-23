package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.DevAiAuthProperties;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.devai.SecretsManagerSecretFetcher;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusPortAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialCheckpointReader;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoPasswordCredentialUpdateAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoTokenSessionAdapter;
import com.ranikunlabs.platform.identity.adapter.productclient.FixedProductClientReader;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialCheckpointPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.PasswordCredentialUpdatePort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.productclient.ProductClientReader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Wiring for {@code platform.identity.store=dynamodb} (RPL-561, RPL-559 단계 2 T-01·T-02·T-10).
 *
 * <p>Exposes the general-path ports that have a DynamoDB adapter: account status ({@link AccountStatusPort}),
 * registration ({@link AccountRegistrationPort}), and credentials ({@link CredentialPort}), and refresh sessions ({@link TokenSessionPort}, RPL-563). All of them are
 * gated by {@link IdentityStore.DynamoCondition}, so {@code store=jpa} creates none of them.
 *
 * <p>Key and setting reuse (no new defaults, one key space for the shared Identity table):
 * <ul>
 *   <li>The email index key is the Dev AI one: {@code platform.identity.dev-ai-auth.email-key-secret-id} and
 *       {@code email-key-id}, with the same {@link HmacEmailIndexKeyer} implementation. Two keys would split the
 *       email uniqueness space on the shared table, so there is no separate general-path key.</li>
 *   <li>The pending window is Dev AI's {@code platform.identity.dev-ai-auth.pending-window-seconds}. The general
 *       path may override it with {@code platform.identity.registration.pending-window-seconds}. If neither is set,
 *       startup fails. Dev AI has no code default for this value, so none is added here.</li>
 *   <li>Login failure limit and lockout use the Dev AI defaults ({@link DevAiAuthProperties}).</li>
 * </ul>
 * Keys are read lazily on first use (the same fetcher as Dev AI), so cold start reads no secret.
 *
 * <p>The readiness bean fails fast in two cases: the DynamoDB store is selected without its prerequisite
 * (account-status enabled with complete settings), or a relational-only composition is also switched on. Every
 * port bean takes the readiness bean as a parameter, so the check runs before any port is created.
 */
@Configuration(proxyBeanMethods = false)
@Conditional(IdentityStore.DynamoCondition.class)
@EnableConfigurationProperties(IdentityAccountStatusProperties.class)
public class IdentityDynamoStoreConfiguration {

    /**
     * Compositions that need the relational store or Redis. None of them can run with store=dynamodb, except Finance
     * reference login when {@link #financeLoginSupported} holds (RPL-564).
     */
    static final List<String> RELATIONAL_ONLY_FLAGS = List.of(
            "platform.identity.auth.enabled",
            "platform.identity.carelog-registration.enabled",
            "platform.identity.finance-reference.enabled",
            "platform.identity.shared-signup.enabled");

    private static final String FINANCE_REFERENCE = "platform.identity.finance-reference.enabled";
    private static final String FINANCE_REFERENCE_SIGNUP = "platform.identity.finance-reference.signup.enabled";
    private static final String GENERAL_PATH = "platform.identity.general-path.enabled";

    static final String IDENTITY_TABLE = "platform.identity.dev-ai-auth.identity-table";
    static final String EMAIL_KEY_SECRET_ID = "platform.identity.dev-ai-auth.email-key-secret-id";
    static final String EMAIL_KEY_ID = "platform.identity.dev-ai-auth.email-key-id";
    static final String DEV_AI_PENDING_WINDOW = "platform.identity.dev-ai-auth.pending-window-seconds";
    static final String REGISTRATION_PENDING_WINDOW_OVERRIDE = "platform.identity.registration.pending-window-seconds";
    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;

    @Bean
    IdentityDynamoStoreReadiness identityDynamoStoreReadiness(
            IdentityAccountStatusProperties properties, Environment environment) {
        if (!properties.enabled()) {
            throw new IllegalStateException(
                    "platform.identity.store=dynamodb requires platform.identity.account-status.enabled=true");
        }
        properties.requireCompleteWhenEnabled();
        List<String> enabled = new ArrayList<>();
        for (String flag : RELATIONAL_ONLY_FLAGS) {
            if (environment.getProperty(flag, Boolean.class, false)
                    && !(FINANCE_REFERENCE.equals(flag) && financeLoginSupported(environment))) {
                enabled.add(flag);
            }
        }
        if (!enabled.isEmpty()) {
            throw new IllegalStateException(
                    "platform.identity.store=dynamodb cannot be combined with relational-only compositions: "
                            + String.join(", ", enabled) + " must be false");
        }
        return new IdentityDynamoStoreReadiness();
    }

    /** Finance login needs the general-path ports. Finance signup has no DynamoDB implementation yet. */
    private static boolean financeLoginSupported(Environment environment) {
        return environment.getProperty(GENERAL_PATH, Boolean.class, false)
                && !environment.getProperty(FINANCE_REFERENCE_SIGNUP, Boolean.class, false);
    }

    /** General-path override first, then the Dev AI value. Neither set fails startup; no default is invented. */
    static long pendingWindowSeconds(Environment environment) {
        Long value = environment.getProperty(REGISTRATION_PENDING_WINDOW_OVERRIDE, Long.class);
        if (value == null) {
            value = environment.getProperty(DEV_AI_PENDING_WINDOW, Long.class);
        }
        if (value == null || value < 1) {
            throw new IllegalStateException("platform.identity.store=dynamodb requires " + REGISTRATION_PENDING_WINDOW_OVERRIDE
                    + " or " + DEV_AI_PENDING_WINDOW + " (a positive number of seconds)");
        }
        return value;
    }

    static String requiredProperty(Environment environment, String name) {
        String value = environment.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("platform.identity.store=dynamodb requires " + name);
        }
        return value;
    }

    /**
     * General-path ports (RPL-561 R1). Off by default ({@code platform.identity.general-path.enabled=false}), so
     * store=dynamodb without this flag starts exactly as before (the Lambda runtime does not set it). When ON, the Dev AI
     * key and pending settings are required and a missing value fails startup (fail-closed).
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "platform.identity.general-path", name = "enabled", havingValue = "true")
    static class GeneralPathPortConfiguration {

        /** Account-status read port for the general path. Reads go through the mirror, which is ConsistentRead. */
        @Bean
        AccountStatusPort accountStatusPort(
                IdentityDynamoStoreReadiness readiness, AccountStatusMirrorPort mirror,
                IdentityAccountStatusProperties properties) {
            properties.requireCompleteWhenEnabled();
            return new DynamoAccountStatusPortAdapter(mirror);
        }

        /** Email index key provider: the Dev AI key (secret id and keyId), fetched lazily. */
        @Bean
        EmailIndexKeyProvider identityEmailIndexKeyProvider(
                IdentityDynamoStoreReadiness readiness, Environment environment,
                ObjectProvider<LazySecretKeyProvider.SecretFetcher> fetchers) {
            return LazySecretKeyProvider.forEmailIndex(
                    requiredProperty(environment, EMAIL_KEY_SECRET_ID),
                    requiredProperty(environment, EMAIL_KEY_ID),
                    fetchers.getIfAvailable(SecretsManagerSecretFetcher::new));
        }

        /** The same HMAC keyer implementation Dev AI uses, over the same key provider. */
        @Bean
        EmailIndexKeyer identityEmailIndexKeyer(
                IdentityDynamoStoreReadiness readiness, EmailIndexKeyProvider keys) {
            return new HmacEmailIndexKeyer(keys);
        }

        @Bean
        AccountRegistrationPort accountRegistrationPort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo,
                IdentityAccountStatusProperties properties, EmailIndexKeyer keyer, Environment environment) {
            return registrationAdapter(dynamo, properties, keyer, environment);
        }

        /** 제품 동의 없는 공통 계정 생성(부록 R.5). 메서드 참조라 {@link AccountRegistrationPort} Bean은 하나로 유지된다. */
        @Bean
        CommonAccountRegistrationPort commonAccountRegistrationPort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo,
                IdentityAccountStatusProperties properties, EmailIndexKeyer keyer, Environment environment) {
            return registrationAdapter(dynamo, properties, keyer, environment)::registerCommon;
        }

        private static DynamoAccountRegistrationAdapter registrationAdapter(
                DynamoDbClient dynamo, IdentityAccountStatusProperties properties, EmailIndexKeyer keyer,
                Environment environment) {
            properties.requireCompleteWhenEnabled();
            return new DynamoAccountRegistrationAdapter(
                    dynamo,
                    requiredProperty(environment, IDENTITY_TABLE),
                    properties.accountStatusTable(),
                    Clock.systemUTC(),
                    Duration.ofSeconds(pendingWindowSeconds(environment)),
                    CONFLICT_RETRY_DELAY_MILLIS,
                    keyer);
        }

        /**
         * Refresh-session store (RPL-563, T-03·T-06): login replace, rotation, logout and block revoke without Aurora.
         * Uses the identity table for sessions and the account-status table for the ACTIVE check at login.
         */
        @Bean
        TokenSessionPort tokenSessionPort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo,
                IdentityAccountStatusProperties properties, Environment environment) {
            properties.requireCompleteWhenEnabled();
            return new DynamoTokenSessionAdapter(
                    dynamo,
                    requiredProperty(environment, IDENTITY_TABLE),
                    properties.accountStatusTable(),
                    Clock.systemUTC(),
                    CONFLICT_RETRY_DELAY_MILLIS);
        }

        /** 비밀번호 로그인의 세션 저장이 확인할 자격증명 버전(RPL-559). {@link TokenSessionPort}와 항상 함께 켜진다. */
        @Bean
        CredentialCheckpointPort credentialCheckpointPort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo, Environment environment) {
            return new DynamoCredentialCheckpointReader(dynamo, requiredProperty(environment, IDENTITY_TABLE));
        }

        @Bean
        CredentialPort credentialPort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo, PasswordEncoder passwordEncoder,
                EmailIndexKeyProvider keys, IdentityAccountStatusProperties properties, Environment environment) {
            properties.requireCompleteWhenEnabled();
            return new DynamoCredentialAdapter(
                    dynamo,
                    requiredProperty(environment, IDENTITY_TABLE),
                    passwordEncoder,
                    Clock.systemUTC(),
                    environment.getProperty("platform.identity.dev-ai-auth.login-failure-limit", Integer.class,
                            DevAiAuthProperties.DEFAULT_LOGIN_FAILURE_LIMIT),
                    environment.getProperty("platform.identity.dev-ai-auth.login-lockout-seconds", Long.class,
                            DevAiAuthProperties.DEFAULT_LOGIN_LOCKOUT_SECONDS),
                    keys);
        }

        /** Password change by account ID (RPL-559): same port contract as the relational adapter. */
        @Bean
        PasswordCredentialUpdatePort passwordCredentialUpdatePort(
                IdentityDynamoStoreReadiness readiness, DynamoDbClient dynamo, PasswordEncoder passwordEncoder,
                IdentityAccountStatusProperties properties, Environment environment) {
            properties.requireCompleteWhenEnabled();
            return new DynamoPasswordCredentialUpdateAdapter(
                    dynamo,
                    requiredProperty(environment, IDENTITY_TABLE),
                    properties.accountStatusTable(),
                    passwordEncoder,
                    CONFLICT_RETRY_DELAY_MILLIS);
        }

        /** Product clients are fixed configuration, so no table is read (RPL-559). */
        @Bean
        ProductClientReader productClientReader(IdentityDynamoStoreReadiness readiness) {
            return new FixedProductClientReader();
        }
    }

    /** Marker bean: the DynamoDB store prerequisites passed. */
    public record IdentityDynamoStoreReadiness() {
    }
}
