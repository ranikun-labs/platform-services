package com.ranikunlabs.platform.devaigrant;

import software.amazon.awssdk.regions.Region;

import java.net.URI;

/**
 * The AWS endpoints the operator CLI may call (RPL-447, PS100-R3-M01).
 *
 * <p>The SDK resolves an endpoint from several sources: the client builder, the environment, JVM system properties,
 * and the shared config file ({@code endpoint_url}, including the per-service {@code services} section). A value set
 * on the builder wins over all of them. Each client in this CLI therefore sets its endpoint on the builder, so a
 * profile in {@code ~/.aws/config} or {@code AWS_CONFIG_FILE} cannot move a trusted read or write.
 *
 * <p>The region is fixed to {@link #REGION}. It is the only region this repository's AWS resources use. The values are
 * code constants, not settings. The DynamoDB value is also passed to the identity module as its endpoint override, so
 * the identity module does not change its own behavior.
 */
final class TrustedAwsEndpoints {

    /** The one region for SSM, STS, and DynamoDB in this CLI. */
    static final Region REGION = Region.AP_NORTHEAST_2;

    static final URI SSM = URI.create("https://ssm.ap-northeast-2.amazonaws.com");
    static final URI STS = URI.create("https://sts.ap-northeast-2.amazonaws.com");
    static final URI DYNAMODB = URI.create("https://dynamodb.ap-northeast-2.amazonaws.com");
    /** Email HMAC key read for find-account (RPL-537). Pinned on the builder like the other clients. */
    static final URI SECRETS_MANAGER = URI.create("https://secretsmanager.ap-northeast-2.amazonaws.com");

    private TrustedAwsEndpoints() {
    }
}
