package com.ranikunlabs.platform.devaigrant;

/**
 * Returns the ARN of the authenticated principal that runs this CLI. The production adapter calls AWS STS
 * GetCallerIdentity. Tests replace it with a fake, so no test calls AWS.
 */
public interface CallerIdentityPort {

    /**
     * @return the principal ARN as reported by the authenticated caller
     * @throws RuntimeException when the principal cannot be verified. The command then refuses to run.
     */
    String currentPrincipalArn();
}
