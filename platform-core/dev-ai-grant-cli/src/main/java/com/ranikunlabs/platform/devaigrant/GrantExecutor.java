package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;

import java.util.UUID;

/**
 * Runs the single grant that the CLI allows. The production implementation checks that the Aurora and DynamoDB
 * targets it is about to connect to are the trusted DEV targets, and only then calls DevAiAccessService.grant.
 * A target mismatch throws {@link TargetMismatchException} before any write.
 */
public interface GrantExecutor {

    GrantResult grant(UUID accountId, String operator, TrustedDevTarget target);
}
