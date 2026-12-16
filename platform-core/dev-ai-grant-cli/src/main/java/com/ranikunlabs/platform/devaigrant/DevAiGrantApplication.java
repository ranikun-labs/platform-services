package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.IdentityAccountStatusConfiguration;
import com.ranikunlabs.platform.identity.adapter.persistence.IdentityPersistenceConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.context.annotation.Import;

/**
 * Minimal Spring context for the grant CLI. It imports only the Aurora ledger and the DynamoDB account-status
 * beans. It does not import the HTTP, authentication, or registration compositions, so the CLI exposes no endpoint.
 * It is not the service application (the service is {@code PlatformCoreApplication} in the app module).
 */
@SpringBootConfiguration
@EnableAutoConfiguration
@Import({IdentityPersistenceConfiguration.class, IdentityAccountStatusConfiguration.class})
public class DevAiGrantApplication {
}
