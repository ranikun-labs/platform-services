package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoFinanceConsentAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoFinanceEnrollmentAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoTermsConsent;
import com.ranikunlabs.platform.identity.adapter.http.FinanceConsentExceptionHandler;
import com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceConsentController;
import com.ranikunlabs.platform.identity.adapter.persistence.FinanceReferenceAccountJpaAdapter;
import com.ranikunlabs.platform.identity.adapter.security.IdentityCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.token.FinanceReferenceJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.application.FinanceReferenceAccessService;
import com.ranikunlabs.platform.identity.application.FinanceTerms;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceReferenceEnrollmentPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Set;
import java.util.UUID;

/** The part of the Finance reference composition that depends on {@code platform.identity.store}. Exactly one side applies. */
@Configuration(proxyBeanMethods = false)
class FinanceReferenceStoreConfiguration {

    private static final String FINANCE = "platform.identity.finance-reference.";
    private static final long CONFLICT_RETRY_DELAY_MILLIS = 40;
    private static final String FAILURE_MIN_RESPONSE = "platform.identity.dev-ai-auth.verification-min-response-millis";

    /** The Dev AI login setting with the same default and limits, so both logins on this store behave alike. */
    static long failureMinResponseMillis(Environment environment) {
        long millis = environment.getProperty(FAILURE_MIN_RESPONSE, Long.class,
                DevAiAuthProperties.DEFAULT_VERIFICATION_MIN_RESPONSE_MILLIS);
        if (millis < 1 || millis > DevAiAuthProperties.MAX_VERIFICATION_MIN_RESPONSE_MILLIS) {
            throw new IllegalStateException(FAILURE_MIN_RESPONSE + " must be between 1 and "
                    + DevAiAuthProperties.MAX_VERIFICATION_MIN_RESPONSE_MILLIS);
        }
        return millis;
    }

    /**
     * The Finance terms list, in the {@link TermsCatalog} format. Empty by default: startup succeeds, but this store then
     * refuses every Finance login. A malformed list stops startup. Do not fill it in any environment before the account
     * erasure tool in use stops on product consent records (appendix R.5).
     *
     * <p>Activation condition (RPL-559): keep the list empty until the account erasure tool recognizes consent rows that
     * carry a product. An empty list stores no Finance consent.
     */
    static TermsCatalog financeTerms(Environment environment) {
        try {
            return TermsCatalog.parse(environment.getProperty(FINANCE + "terms"),
                    environment.getProperty(FINANCE + "privacy-notice-version"));
        } catch (IllegalStateException malformed) {
            throw new IllegalStateException(FINANCE + "terms and privacy-notice-version are not usable", malformed);
        }
    }

    /** PostgreSQL store: the existing composition, unchanged. */
    @Configuration(proxyBeanMethods = false)
    @Conditional(IdentityStore.JpaCondition.class)
    @Import({IdentityCredentialAdapter.class, FinanceReferenceAccountJpaAdapter.class})
    static class JpaStoreConfiguration {

        @Bean
        FinanceReferenceAccessService financeReferenceAccessService(
                CredentialPort credentials,
                Set<UUID> financeReferenceSelectedAccountIds,
                FinanceReferenceEnrollmentPort financeReferenceEnrollment,
                FinanceReferenceJwtAccessTokenIssuer tokenIssuer,
                Environment environment
        ) {
            return new FinanceReferenceAccessService(
                    credentials, financeReferenceSelectedAccountIds, financeReferenceEnrollment, tokenIssuer,
                    FinanceReferenceConfigurationGuard.zeroSelectedAccountsAllowed(
                            FinanceReferenceIdentityConfiguration.signupEnabled(environment), environment));
        }
    }

    /**
     * DynamoDB store: login and first-use consent (RPL-564, RPL-559). Reuses the general-path ports. A token needs an
     * ACTIVE account (contract §3.3), a GRANTED Finance entitlement (appendix R.2), and a valid Finance consent (R.5). The configured allowlist is still validated,
     * but it does not admit an account by itself in this store. Startup needs an explicit DEV environment marker.
     */
    @Configuration(proxyBeanMethods = false)
    @Conditional(IdentityStore.DynamoCondition.class)
    @Import({FinanceReferenceConsentController.class, FinanceConsentExceptionHandler.class})
    static class DynamoStoreConfiguration {

        @Bean
        FinanceReferenceAccessService financeReferenceAccessService(
                IdentityDynamoStoreReadiness readiness,
                CredentialPort credentials,
                AccountStatusPort accountStatus,
                DynamoDbClient dynamo,
                IdentityAccountStatusProperties accountStatusProperties,
                Set<UUID> financeReferenceSelectedAccountIds,
                FinanceReferenceJwtAccessTokenIssuer tokenIssuer,
                ObjectProvider<ResponseTimeFloor.Timing> timing,
                Environment environment
        ) {
            FinanceReferenceConfigurationGuard.requireDevEnvironment(environment);
            String identityTable = IdentityDynamoStoreConfiguration.requiredProperty(
                    environment, IdentityDynamoStoreConfiguration.IDENTITY_TABLE);
            FinanceReferenceEnrollmentPort entitlement = new DynamoFinanceEnrollmentAdapter(dynamo, identityTable);
            FinanceTerms terms = new FinanceTerms(financeTerms(environment), new DynamoTermsConsent(dynamo, identityTable),
                    new DynamoFinanceConsentAdapter(dynamo, identityTable, accountStatusProperties.accountStatusTable(),
                            CONFLICT_RETRY_DELAY_MILLIS), Clock.systemUTC());
            FinanceReferenceEnrollmentPort admission = accountId -> {
                // Always read both, so the number of lookups does not depend on the account.
                boolean active = accountStatus.findStatus(accountId).filter(AccountStatus.ACTIVE::equals).isPresent();
                boolean granted = entitlement.isFinanceEnrolled(accountId);
                return active && granted;
            };
            return FinanceReferenceAccessService.withAttemptLimit(credentials, admission, terms, tokenIssuer,
                    new ResponseTimeFloor(failureMinResponseMillis(environment),
                            timing.getIfAvailable(ResponseTimeFloor.Timing::system)));
        }
    }
}
