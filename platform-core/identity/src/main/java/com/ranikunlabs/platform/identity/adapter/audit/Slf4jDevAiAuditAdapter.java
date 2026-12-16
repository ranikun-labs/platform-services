package com.ranikunlabs.platform.identity.adapter.audit;

import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Writes Dev AI audit records to the Core log under a fixed logger name so that an operator can filter them.
 *
 * <p>The raw account id is never written to the log. Each line carries an {@code accountRef}, the first 32 hex
 * characters of the SHA-256 of the lowercase canonical account id, and a fresh {@code operationId} per call.
 * The reference is an unkeyed hash, so anyone holding a candidate account id can recompute and match it. This is
 * a known limit, and no secret is introduced to remove it.
 */
public class Slf4jDevAiAuditAdapter implements DevAiAuditPort {

    static final String LOGGER_NAME = "identity.dev-ai-audit";

    static final String NO_OPERATOR = "-";

    private static final int ACCOUNT_REF_HEX_LENGTH = 32;

    private final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    /**
     * The {@code operator} field is appended last so that existing parsers keep their field order. A call without
     * an operator writes {@code operator=-}. The caller must pass only a verified principal (see
     * {@code DevAiAccessService.isValidOperator}).
     */
    @Override
    public void record(String operation, UUID accountId, String outcome, String operator) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(outcome);
        String operationId = UUID.randomUUID().toString();
        String operatorField = operator == null ? NO_OPERATOR : operator;
        log.info("dev_ai_audit operationId={} operation={} accountRef={} outcome={} operator={}",
                operationId, operation, accountRef(accountId), outcome, operatorField);
    }

    static String accountRef(UUID accountId) {
        String canonical = accountId.toString().toLowerCase(Locale.ROOT);
        byte[] digest = sha256(canonical.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest).substring(0, ACCOUNT_REF_HEX_LENGTH);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is required of every Java platform implementation, so this path is unreachable in practice.
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
