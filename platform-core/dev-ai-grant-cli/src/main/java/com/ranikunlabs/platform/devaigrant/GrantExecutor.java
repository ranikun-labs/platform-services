package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;

import java.util.UUID;

/** Runs the single grant that the CLI allows. The production implementation calls DevAiAccessService.grant. */
public interface GrantExecutor {

    GrantResult grant(UUID accountId, String operator);
}
