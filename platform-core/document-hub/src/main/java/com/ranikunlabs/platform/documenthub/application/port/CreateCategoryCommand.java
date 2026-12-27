package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;

import java.util.Objects;

public record CreateCategoryCommand(AccountId accountId, Category category, DuplicateGuard duplicateGuard,
                                    DocumentHubLimits limits) {

    public CreateCategoryCommand {
        Objects.requireNonNull(accountId, "accountId");
    }
}
