package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * Entry point for the operator-only grant command. Usage: {@code grant --account-id <uuid>}.
 *
 * <p>Environment: {@code PLATFORM_ENVIRONMENT=dev}, {@code PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED=true},
 * {@code DEV_AI_GRANT_OPERATOR_ARNS=<allowed role or user ARNs>}, plus the datasource and DynamoDB settings that the
 * identity module already reads. The caller's AWS credentials come from the standard provider chain.
 */
public final class DevAiGrantCli {

    private DevAiGrantCli() {
    }

    public static void main(String[] args) {
        // STS is a read-only identity check. It is called only through CallerIdentityPort.
        int exitCode;
        try (StsClient sts = StsClient.builder().region(Region.AWS_GLOBAL).build()) {
            DevAiGrantCommand command = new DevAiGrantCommand(
                    new StsCallerIdentityAdapter(sts),
                    new SpringGrantExecutor(),
                    new Slf4jDevAiAuditAdapter(),
                    System.out,
                    System.err);
            exitCode = command.run(args, System.getenv());
        }
        // Exit only after the STS client is closed. System.exit would skip a finally block.
        System.exit(exitCode);
    }
}
