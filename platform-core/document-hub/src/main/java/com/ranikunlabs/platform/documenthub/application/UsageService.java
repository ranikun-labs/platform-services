package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.UsageState;

import java.util.Objects;

/** 저장 공간 사용량 조회. */
public final class UsageService {

    private final DocumentHubStore store;
    private final DocumentHubLimits limits;

    public UsageService(DocumentHubStore store, DocumentHubLimits limits) {
        this.store = Objects.requireNonNull(store, "store");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    public UsageSummary get(AccountId accountId) {
        Objects.requireNonNull(accountId, "accountId");
        var usage = store.findUsage(accountId);
        return new UsageSummary(usage.usedPercent(limits), usage.state(limits), usage.documentCount(),
                usage.categoryCount());
    }

    /** 무료 사용자에게 바이트 값을 보여 주지 않으므로 넣지 않는다. */
    public record UsageSummary(int usedPercent, UsageState state, int documentCount, int categoryCount) {
    }
}
