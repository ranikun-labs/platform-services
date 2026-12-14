package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.http.SharedSignupInternalHttpConfiguration;
import com.ranikunlabs.platform.identity.adapter.persistence.JdbcSharedSignupStore;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PasswordCredentialJpaRepository;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.signup.OwnerBindingHasher;
import com.ranikunlabs.platform.identity.application.signup.SharedSignupService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * Wires shared signup (contract §3.11). OFF by default ({@code platform.identity.shared-signup.enabled=false}).
 * When off, none of these beans exist: no store, no service, no internal route, no Beta credential check, so the
 * internal endpoints answer 404 and no row is ever written. Turning it on is a separate Owner decision after the
 * contract §3.11.8 activation conditions.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "platform.identity.shared-signup", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(SharedSignupProperties.class)
@Import(SharedSignupInternalHttpConfiguration.class)
public class SharedSignupConfiguration {

    @Bean
    OwnerBindingHasher sharedSignupOwnerBindingHasher(SharedSignupProperties properties) {
        return OwnerBindingHasher.fromText(properties.getOwnerHmacKey());
    }

    @Bean
    JdbcSharedSignupStore sharedSignupStore(
            PlatformAccountJpaRepository accounts,
            PasswordCredentialJpaRepository credentials,
            PasswordEncoder passwords,
            DataSource dataSource,
            PlatformTransactionManager transactionManager
    ) {
        if (!(transactionManager instanceof JpaTransactionManager jpa) || jpa.getDataSource() != dataSource) {
            throw new IllegalStateException("Shared signup requires the Identity JPA datasource and transaction manager");
        }
        return new JdbcSharedSignupStore(accounts, credentials, passwords, new JdbcTemplate(dataSource), transactionManager);
    }

    @Bean
    SharedSignupService sharedSignupService(
            JdbcSharedSignupStore store,
            OwnerBindingHasher hasher,
            SharedSignupProperties properties
    ) {
        return new SharedSignupService(store, hasher, Clock.systemUTC(), properties.requiredExpirySafetySeconds());
    }
}
