package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.IdentityDynamoStoreConfiguration.IdentityDynamoStoreReadiness;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoFinanceEnrollmentAdapter;
import com.ranikunlabs.platform.identity.adapter.persistence.FinanceReferenceAccountJpaAdapter;
import com.ranikunlabs.platform.identity.adapter.security.IdentityCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.token.FinanceReferenceJwtAccessTokenIssuer;
import com.ranikunlabs.platform.identity.application.FinanceReferenceAccessService;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceReferenceEnrollmentPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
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
     * but it does not admit an account by itself in this store.
     */
    @Configuration(proxyBeanMethods = false)
    @Conditional(IdentityStore.DynamoCondition.class)
    static class DynamoStoreConfiguration {

        @Bean
        FinanceReferenceAccessService financeReferenceAccessService(
                IdentityDynamoStoreReadiness readiness,
                CredentialPort credentials,
                AccountStatusPort accountStatus,
                DynamoDbClient dynamo,
                Set<UUID> financeReferenceSelectedAccountIds,
                FinanceReferenceJwtAccessTokenIssuer tokenIssuer,
                Environment environment
        ) {
            FinanceReferenceEnrollmentPort entitlement = new DynamoFinanceEnrollmentAdapter(dynamo,
                    IdentityDynamoStoreConfiguration.requiredProperty(environment, IdentityDynamoStoreConfiguration.IDENTITY_TABLE));
            CredentialPort storeCredentials = (loginId, password) -> {
                try {
                    return credentials.authenticate(loginId, password);
                } catch (IllegalStateException keyUnavailable) {
                    // The index key could not be loaded. Report it as an unavailable store, not as bad credentials.
                    throw new AccountStatusStoreException("credential key is unavailable", keyUnavailable);
                }
            };
            return new FinanceReferenceAccessService(
                    storeCredentials, Set.of(),
                    accountId -> accountStatus.findStatus(accountId).filter(AccountStatus.ACTIVE::equals).isPresent()
                            && entitlement.isFinanceEnrolled(accountId),
                    tokenIssuer, true);
        }
    }
}
