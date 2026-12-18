package com.ranikunlabs.platform.devaigrant;

import java.util.List;
import java.util.Set;

/**
 * The only DEV target this CLI may write to, and the only operator role it accepts (RPL-447, PS100-R2-M01).
 *
 * <p>The values are not in the code and not in the environment. {@link #load} reads them from seven fixed SSM Parameter
 * Store paths. The paths are constants in this class, so no environment variable, CLI argument, or Spring setting can
 * move them. A read failure, a missing value, or a blank value refuses the run before the STS call and before any
 * Spring context exists.
 *
 * <p>Owner: the parameter values are owned by Terraform in the operations session (DEC-085). This CLI only reads them.
 */
public record TrustedDevTarget(
        String accountId,
        Set<String> operatorRoleArns,
        String region,
        String auroraHost,
        String auroraDatabase,
        String accountStatusTable,
        String handoffTable,
        String identityTable) {

    /** Every trusted path lives under this prefix. Each value is a plain String, read without decryption. */
    public static final String PARAMETER_PREFIX = "/dev/platform/devai-grant/";

    public static final String PATH_ACCOUNT_ID = PARAMETER_PREFIX + "aws-account-id";
    public static final String PATH_OPERATOR_ROLE_ARN = PARAMETER_PREFIX + "operator-role-arn";
    public static final String PATH_REGION = PARAMETER_PREFIX + "region";
    public static final String PATH_AURORA_HOST = PARAMETER_PREFIX + "aurora-host";
    public static final String PATH_AURORA_DATABASE = PARAMETER_PREFIX + "aurora-database";
    public static final String PATH_ACCOUNT_STATUS_TABLE = PARAMETER_PREFIX + "account-status-table";
    public static final String PATH_HANDOFF_TABLE = PARAMETER_PREFIX + "handoff-table";
    /** DynamoDB-mode only: the identity table (recovery marks and audit). Not read in JPA mode. */
    public static final String PATH_IDENTITY_TABLE = PARAMETER_PREFIX + "identity-table";

    /** The read order of the seven values. The order is fixed so that the failure message is deterministic. */
    public static final List<String> PATHS = List.of(
            PATH_ACCOUNT_ID,
            PATH_OPERATOR_ROLE_ARN,
            PATH_REGION,
            PATH_AURORA_HOST,
            PATH_AURORA_DATABASE,
            PATH_ACCOUNT_STATUS_TABLE,
            PATH_HANDOFF_TABLE);

    /** DynamoDB-mode read order. The Aurora host and database are not needed and are not read. */
    public static final List<String> DYNAMODB_PATHS = List.of(
            PATH_ACCOUNT_ID,
            PATH_OPERATOR_ROLE_ARN,
            PATH_REGION,
            PATH_ACCOUNT_STATUS_TABLE,
            PATH_HANDOFF_TABLE,
            PATH_IDENTITY_TABLE);

    public TrustedDevTarget {
        operatorRoleArns = Set.copyOf(operatorRoleArns);
    }

    /**
     * Reads all seven values. Any failure stops the load and no other call is made.
     *
     * @throws ParameterUnavailableException when a value cannot be read, is missing or blank, or the operator role
     *     value is not a valid operator ARN
     */
    public static TrustedDevTarget load(TrustedParameterSource source) {
        return load(source, StoreMode.JPA);
    }

    /**
     * @param mode {@link StoreMode#JPA} reads the seven values above. {@link StoreMode#DYNAMODB} reads the six values in
     *     {@link #DYNAMODB_PATHS} and leaves the Aurora fields {@code null}.
     */
    public static TrustedDevTarget load(TrustedParameterSource source, StoreMode mode) {
        if (mode == StoreMode.DYNAMODB) {
            return loadDynamoDb(source);
        }
        String accountId = read(source, PATH_ACCOUNT_ID);
        String operatorRoleArn = read(source, PATH_OPERATOR_ROLE_ARN);
        String region = read(source, PATH_REGION);
        String auroraHost = read(source, PATH_AURORA_HOST);
        String auroraDatabase = read(source, PATH_AURORA_DATABASE);
        String accountStatusTable = read(source, PATH_ACCOUNT_STATUS_TABLE);
        String handoffTable = read(source, PATH_HANDOFF_TABLE);
        if (OperatorRoleArn.ofIamRole(operatorRoleArn).isEmpty()) {
            throw new ParameterUnavailableException(
                    "SSM 값(" + PATH_OPERATOR_ROLE_ARN + ")의 형식이 운영자 역할 ARN이 아니라서 거부합니다.");
        }
        return new TrustedDevTarget(
                accountId,
                Set.of(operatorRoleArn),
                region,
                auroraHost,
                auroraDatabase,
                accountStatusTable,
                handoffTable,
                null);
    }

    private static TrustedDevTarget loadDynamoDb(TrustedParameterSource source) {
        String accountId = read(source, PATH_ACCOUNT_ID);
        String operatorRoleArn = read(source, PATH_OPERATOR_ROLE_ARN);
        String region = read(source, PATH_REGION);
        String accountStatusTable = read(source, PATH_ACCOUNT_STATUS_TABLE);
        String handoffTable = read(source, PATH_HANDOFF_TABLE);
        String identityTable = read(source, PATH_IDENTITY_TABLE);
        if (OperatorRoleArn.ofIamRole(operatorRoleArn).isEmpty()) {
            throw new ParameterUnavailableException(
                    "SSM 값(" + PATH_OPERATOR_ROLE_ARN + ")의 형식이 운영자 역할 ARN이 아니라서 거부합니다.");
        }
        return new TrustedDevTarget(
                accountId,
                Set.of(operatorRoleArn),
                region,
                null,
                null,
                accountStatusTable,
                handoffTable,
                identityTable);
    }

    private static String read(TrustedParameterSource source, String path) {
        String value;
        try {
            value = source.read(path);
        } catch (ParameterUnavailableException refused) {
            throw refused;
        } catch (RuntimeException failure) {
            throw new ParameterUnavailableException("SSM 값(" + path + ")을 읽지 못해 거부합니다.");
        }
        if (value == null || value.isBlank()) {
            throw new ParameterUnavailableException("SSM 값(" + path + ")이 없거나 비어 있어 거부합니다.");
        }
        return value;
    }
}
