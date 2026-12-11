package com.ranikunlabs.platform.identity.adapter.persistence;

import com.ranikunlabs.platform.identity.adapter.persistence.entity.PlatformAccountEntity;
import com.ranikunlabs.platform.identity.adapter.persistence.repository.PlatformAccountJpaRepository;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Function;

/**
 * Aurora ledger for account status. Each call is one transaction with a pessimistic row lock. The
 * work's return value is returned only after the commit succeeds.
 */
@Component
public class JpaAccountStatusLedgerAdapter implements AccountStatusLedgerPort {

    private final PlatformAccountJpaRepository repository;
    private final TransactionTemplate transactionTemplate;

    public JpaAccountStatusLedgerAdapter(
            PlatformAccountJpaRepository repository,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = repository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Override
    public <T> T withLockedAccount(UUID accountId, Function<LockedAccountStatus, T> work) {
        T result = transactionTemplate.execute(status -> {
            PlatformAccountEntity account = repository.findByIdForAccountStatusTransition(accountId)
                    .orElseThrow(AccountStatusNotFoundException::new);
            return work.apply(new LockedEntity(account));
        });
        return result;
    }

    private static final class LockedEntity implements LockedAccountStatus {

        private final PlatformAccountEntity account;

        private LockedEntity(PlatformAccountEntity account) {
            this.account = account;
        }

        @Override
        public AccountStatus status() {
            return account.getStatus();
        }

        @Override
        public long version() {
            return account.getVersion();
        }

        @Override
        public void recordTransition(AccountStatus nextStatus, long nextVersion) {
            account.applyLifecycleTransition(nextStatus, nextVersion);
        }

        @Override
        public String devAiAccess() {
            return account.getDevAiAccess();
        }

        @Override
        public void recordDevAiAccess(String value, long nextVersion) {
            account.applyDevAiAccess(value, nextVersion);
        }
    }
}
