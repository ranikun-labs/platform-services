package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RestoredWithdrawal;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Optional;
import java.util.UUID;

/**
 * Starts the DynamoDB-mode context once per call, after the target check, and closes it. The methods run only after
 * {@link OperatorGate} has passed. The target check is the same listener the grant path uses.
 */
public final class SpringRevokeExecutor implements RevokeExecutor, StatusExecutor {

    @Override
    public Optional<AccountStatusMirror> inspect(UUID accountId, TrustedDevTarget target) {
        return withContext(target, context -> context.getBean(DynamoAccountStatusStoreAdapter.class).read(accountId));
    }

    @Override
    public OperatorRevokeResult revoke(UUID accountId, String operator, String reason, TrustedDevTarget target) {
        return withContext(target, context -> context.getBean(AccountStatusCommandService.class)
                .revokeDevAiByOperator(accountId, operator, reason));
    }

    @Override
    public OperatorStatusResult changeStatus(UUID accountId, OperatorStatusCommand command, String operator, String reason,
                                             Long expectedVersion, RestoredWithdrawal restored, TrustedDevTarget target) {
        return withContext(target, context -> context.getBean(AccountStatusCommandService.class)
                .changeStatusByOperator(accountId, command, operator, reason, expectedVersion, restored));
    }

    private static <T> T withContext(TrustedDevTarget target, java.util.function.Function<ConfigurableApplicationContext, T> work) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(org.springframework.boot.Banner.Mode.OFF)
                .listeners(new SpringGrantExecutor.TargetVerificationListener(target, StoreMode.DYNAMODB))
                .properties(SpringGrantExecutor.trustedProperties(StoreMode.DYNAMODB))
                .run()) {
            return work.apply(context);
        }
    }
}
