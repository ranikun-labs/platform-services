package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.util.HashMap;
import java.util.Map;

/**
 * Entry point for the operator-only grant command. Usage: {@code grant --account-id <uuid>}.
 *
 * <p>The operator role and the DEV target (account, Aurora host and database, DynamoDB region and tables) are read from
 * seven fixed SSM Parameter Store paths in {@link TrustedDevTarget}. No environment variable, argument, or setting can
 * change the paths or the region. The environment must declare {@code PLATFORM_ENVIRONMENT=dev} and
 * {@code PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED=true}, plus the datasource and DynamoDB settings that the identity
 * module already reads. The caller's AWS credentials come from the standard provider chain.
 */
public final class DevAiGrantCli {

    private DevAiGrantCli() {
    }

    public static void main(String[] args) {
        Map<String, String> env = System.getenv();
        Map<String, String> systemProperties = new HashMap<>();
        for (String name : System.getProperties().stringPropertyNames()) {
            systemProperties.put(name, System.getProperty(name));
        }
        // STS is a read-only identity check. It is called only through CallerIdentityPort.
        int exitCode;
        try (StsClient sts = newStsClient();
             SsmTrustedParameterSource parameters = new SsmTrustedParameterSource(
                     env, systemProperties, DevAiGrantCli::newSsmClient)) {
            if (args != null && args.length > 0 && DevAiAccountLookupCommand.COMMAND.equals(args[0])) {
                // Read-only lookup (RPL-537). It never reaches the grant executor, so it cannot write.
                exitCode = new DevAiAccountLookupCommand(
                        new StsCallerIdentityAdapter(sts),
                        parameters,
                        new Slf4jDevAiAuditAdapter(),
                        DynamoAccountLookupPort.factory(),
                        System.out,
                        System.err).run(args, env);
            } else if (args != null && args.length > 0 && DevAiRevokeCommand.COMMAND.equals(args[0])) {
                // Operator revoke (RPL-611). Confirm mode by default. Only --execute writes, through the identity service.
                exitCode = new DevAiRevokeCommand(
                        new StsCallerIdentityAdapter(sts),
                        new SpringRevokeExecutor(),
                        new Slf4jDevAiAuditAdapter(),
                        parameters,
                        System.out,
                        System.err).run(args, env);
            } else if (args != null && args.length > 0 && DevAiStatusCommand.handles(args[0])) {
                // Operator suspend, unsuspend, withdraw (RPL-626). Confirm mode by default, like revoke.
                exitCode = new DevAiStatusCommand(
                        new StsCallerIdentityAdapter(sts),
                        new SpringRevokeExecutor(),
                        new Slf4jDevAiAuditAdapter(),
                        parameters,
                        System.out,
                        System.err).run(args, env);
            } else {
                DevAiGrantCommand command = new DevAiGrantCommand(
                        new StsCallerIdentityAdapter(sts),
                        new SpringGrantExecutor(),
                        new Slf4jDevAiAuditAdapter(),
                        parameters,
                        System.out,
                        System.err);
                exitCode = command.run(args, env);
            }
        }
        // Exit only after the STS and SSM clients are closed. System.exit would skip a finally block.
        System.exit(exitCode);
    }

    /**
     * Builds the STS client with the official regional endpoint set on the builder, so a shared-config endpoint_url
     * cannot redirect it. The region changes from the global endpoint to the regional one. GetCallerIdentity is
     * not region-specific, so the caller identity check is unchanged.
     */
    static StsClient newStsClient() {
        return StsClient.builder()
                .region(TrustedAwsEndpoints.REGION)
                .endpointOverride(TrustedAwsEndpoints.STS)
                .build();
    }

    /** Builds the SSM client with the official endpoint set on the builder. Only the fixed region is accepted. */
    static SsmClient newSsmClient(Region region) {
        if (!TrustedAwsEndpoints.REGION.equals(region)) {
            throw new IllegalArgumentException("SSM 리전은 고정 리전만 허용합니다.");
        }
        return SsmClient.builder()
                .region(region)
                .endpointOverride(TrustedAwsEndpoints.SSM)
                .build();
    }
}
