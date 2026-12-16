package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * Entry point for the operator-only grant command. Usage: {@code grant --account-id <uuid>}.
 *
 * <p>The operator roles and the DEV target (account, Aurora host and database, DynamoDB region and tables) are fixed in
 * {@link TrustedDevTarget#BUILT_IN}. Environment variables cannot change them. The environment must also declare
 * {@code PLATFORM_ENVIRONMENT=dev} and {@code PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED=true}, plus the datasource and
 * DynamoDB settings that the identity module already reads. The caller's AWS credentials come from the standard
 * provider chain.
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
                    TrustedDevTarget.BUILT_IN,
                    System.out,
                    System.err);
            exitCode = command.run(args, System.getenv());
        }
        // Exit only after the STS client is closed. System.exit would skip a finally block.
        System.exit(exitCode);
    }
}
