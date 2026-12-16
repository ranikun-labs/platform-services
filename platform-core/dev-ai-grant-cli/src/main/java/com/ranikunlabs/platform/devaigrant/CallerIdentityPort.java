package com.ranikunlabs.platform.devaigrant;

/**
 * Returns the authenticated principal that runs this CLI. The production adapter calls AWS STS
 * GetCallerIdentity. Tests replace it with a fake, so no test calls AWS.
 */
public interface CallerIdentityPort {

    /**
     * @return the principal ARN and the AWS account ID as reported by the authenticated caller
     * @throws RuntimeException when the principal cannot be verified. The command then refuses to run.
     */
    CallerIdentity currentCaller();

    /** The ARN and the account that STS reports for the current credentials. */
    record CallerIdentity(String arn, String account) {
    }
}
