package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.UUID;

/**
 * Starts the minimal context, runs one {@link DevAiAccessService#grant} call, and closes the context. The gate
 * in {@link DevAiGrantCommand} has already passed when this runs. The account-status flag is set here so that the
 * DevAiAccessService bean exists only for this process.
 */
public final class SpringGrantExecutor implements GrantExecutor {

    @Override
    public GrantResult grant(UUID accountId, String operator) {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(DevAiGrantApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(org.springframework.boot.Banner.Mode.OFF)
                .properties(
                        "platform.identity.account-status.enabled=true",
                        "platform.identity.runtime-only=true",
                        "spring.flyway.enabled=false")
                .run()) {
            return context.getBean(DevAiAccessService.class).grant(accountId, operator);
        }
    }
}
