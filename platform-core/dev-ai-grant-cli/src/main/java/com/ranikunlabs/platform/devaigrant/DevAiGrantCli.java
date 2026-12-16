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
            DevAiGrantCommand command = new DevAiGrantCommand(
                    new StsCallerIdentityAdapter(sts),
                    new SpringGrantExecutor(),
                    new Slf4jDevAiAuditAdapter(),
                    parameters,
                    System.out,
                    System.err);
            exitCode = command.run(args, env);
        }
        // Exit only after the STS and SSM clients are closed. System.exit would skip a finally block.
        System.exit(exitCode);
    }

    /** Builds the STS client. Package-private so that the endpoint tests can call the same factory as the CLI. */
    static StsClient newStsClient() {
        return StsClient.builder().region(Region.AWS_GLOBAL).build();
    }

    /** Builds the SSM client for the given region. Package-private so that the endpoint tests can call it. */
    static SsmClient newSsmClient(Region region) {
        return SsmClient.builder().region(region).build();
    }
}
