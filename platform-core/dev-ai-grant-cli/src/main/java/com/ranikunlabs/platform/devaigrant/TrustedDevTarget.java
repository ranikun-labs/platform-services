package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;

import java.util.Set;

/**
 * The only DEV target this CLI may write to, and the only operator roles it accepts (RPL-447, PS100-R2-M01).
 *
 * <p>The values are compiled into the CLI jar, so a change goes through a reviewed PR. Environment variables cannot
 * add an operator or move the target. The CLI build is the trust anchor and the environment is not.
 *
 * <p>{@link #BUILT_IN} keeps {@code PLACEHOLDER} values until a reviewed PR fills in the real DEV identifiers before
 * deployment. While a placeholder is present, every run is refused (fail-closed). Never guess a real value.
 */
public record TrustedDevTarget(
        String accountId,
        Set<String> operatorRoleArns,
        String region,
        String auroraHost,
        String auroraDatabase,
        String accountStatusTable,
        String handoffTable) {

    static final String PLACEHOLDER = "PLACEHOLDER";

    /** The production target. Filled in by a reviewed PR before deployment. */
    public static final TrustedDevTarget BUILT_IN = new TrustedDevTarget(
            "PLACEHOLDER_DEV_ACCOUNT_ID",
            Set.of("arn:aws:sts::PLACEHOLDER_DEV_ACCOUNT_ID:assumed-role/PLACEHOLDER_DEV_AI_OPERATOR_ROLE"),
            "PLACEHOLDER_DEV_REGION",
            "PLACEHOLDER_DEV_AURORA_HOST",
            "PLACEHOLDER_DEV_AURORA_DATABASE",
            "PLACEHOLDER_DEV_ACCOUNT_STATUS_TABLE",
            "PLACEHOLDER_DEV_HANDOFF_TABLE");

    public TrustedDevTarget {
        operatorRoleArns = Set.copyOf(operatorRoleArns);
    }

    /**
     * @return true only when every identifier is set, none is a placeholder, and every operator entry is a valid ARN.
     */
    public boolean isComplete() {
        return isFilled(accountId)
                && isFilled(region)
                && isFilled(auroraHost)
                && isFilled(auroraDatabase)
                && isFilled(accountStatusTable)
                && isFilled(handoffTable)
                && !operatorRoleArns.isEmpty()
                && operatorRoleArns.stream().allMatch(arn -> isFilled(arn) && DevAiAccessService.isValidOperator(arn));
    }

    private static boolean isFilled(String value) {
        return value != null && !value.isBlank() && !value.contains(PLACEHOLDER);
    }
}
