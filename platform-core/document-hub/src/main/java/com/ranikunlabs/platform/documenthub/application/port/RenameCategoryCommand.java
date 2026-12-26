package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;

import java.time.Instant;
import java.util.Objects;

public record RenameCategoryCommand(AccountId accountId, CategoryId categoryId, int expectedVersion,
                                    DisplayText newName, Instant now) {

    public RenameCategoryCommand {
        Objects.requireNonNull(accountId, "accountId");
    }
}
