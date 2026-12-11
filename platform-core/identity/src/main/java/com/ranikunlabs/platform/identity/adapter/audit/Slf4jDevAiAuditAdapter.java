package com.ranikunlabs.platform.identity.adapter.audit;

import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.UUID;

/**
 * Writes Dev AI audit records to the Core log under a fixed logger name so that an operator can filter them.
 * The log line carries only the operation, account id, and outcome.
 */
public class Slf4jDevAiAuditAdapter implements DevAiAuditPort {

    static final String LOGGER_NAME = "identity.dev-ai-audit";

    private final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    @Override
    public void record(String operation, UUID accountId, String outcome) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(outcome);
        log.info("dev_ai_audit operation={} accountId={} outcome={}", operation, accountId, outcome);
    }
}
