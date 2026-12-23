package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoFinanceEnrollmentAdapter;
import com.ranikunlabs.platform.identity.adapter.persistence.FinanceReferenceAccountJpaAdapter;
import com.ranikunlabs.platform.identity.adapter.security.IdentityCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.token.FinanceReferenceJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.application.FinanceReferenceAccessService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceReferenceEnrollmentPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.util.Set;
import java.util.UUID;

/** The part of the Finance reference composition that depends on {@code platform.identity.store}. Exactly one side applies. */
@Configuration(proxyBeanMethods = false)
class FinanceReferenceStoreConfiguration {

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
     * DynamoDB store: login only (RPL-564). Reuses the general-path ports. Admission needs both an ACTIVE account
     * (contract §3.3) and a GRANTED Finance entitlement (appendix M.2). The configured allowlist is still validated,
     * but it does not admit an account by itself in this store. Startup needs an explicit DEV environment marker.
     */
    @Configuration(proxyBeanMethods = false)
    @Conditional(IdentityStore.DynamoCondition.class)
    static class DynamoStoreConfiguration {

        private static final String FAILURE_MIN_RESPONSE = "platform.identity.dev-ai-auth.verification-min-response-millis";

        @Bean
        FinanceReferenceAccessService financeReferenceAccessService(
                IdentityDynamoStoreReadiness readiness,
                CredentialPort credentials,
                AccountStatusPort accountStatus,
                DynamoDbClient dynamo,
                Set<UUID> financeReferenceSelectedAccountIds,
                FinanceReferenceJwtAccessTokenIssuer tokenIssuer,
                ObjectProvider<ResponseTimeFloor.Timing> timing,
                Environment environment
        ) {
            FinanceReferenceConfigurationGuard.requireDevEnvironment(environment);
            FinanceReferenceEnrollmentPort entitlement = new DynamoFinanceEnrollmentAdapter(dynamo,
                    IdentityDynamoStoreConfiguration.requiredProperty(environment, IdentityDynamoStoreConfiguration.IDENTITY_TABLE));
            FinanceReferenceEnrollmentPort admission = accountId -> {
                // Always read both, so the number of lookups does not depend on the account.
                boolean active = accountStatus.findStatus(accountId).filter(AccountStatus.ACTIVE::equals).isPresent();
                boolean granted = entitlement.isFinanceEnrolled(accountId);
                return active && granted;
            };
            return FinanceReferenceAccessService.withAttemptLimit(credentials, admission, tokenIssuer,
                    new ResponseTimeFloor(failureMinResponseMillis(environment),
                            timing.getIfAvailable(ResponseTimeFloor.Timing::system)));
        }

        /** The Dev AI login setting with the same default and limits, so both logins on this store behave alike. */
        private static long failureMinResponseMillis(Environment environment) {
            long millis = environment.getProperty(FAILURE_MIN_RESPONSE, Long.class,
                    DevAiAuthProperties.DEFAULT_VERIFICATION_MIN_RESPONSE_MILLIS);
            if (millis < 1 || millis > DevAiAuthProperties.MAX_VERIFICATION_MIN_RESPONSE_MILLIS) {
                throw new IllegalStateException(FAILURE_MIN_RESPONSE + " must be between 1 and "
                        + DevAiAuthProperties.MAX_VERIFICATION_MIN_RESPONSE_MILLIS);
            }
            return millis;
        }
    }
}
