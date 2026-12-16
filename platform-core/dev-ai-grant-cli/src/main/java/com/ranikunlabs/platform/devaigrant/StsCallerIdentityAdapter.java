package com.ranikunlabs.platform.devaigrant;

import software.amazon.awssdk.services.sts.StsClient;

import java.util.Objects;

/** Reads the caller's ARN and account from AWS STS GetCallerIdentity. The SDK types stay inside this adapter. */
public final class StsCallerIdentityAdapter implements CallerIdentityPort {

    private final StsClient sts;

    public StsCallerIdentityAdapter(StsClient sts) {
        this.sts = Objects.requireNonNull(sts);
    }

    @Override
    public CallerIdentity currentCaller() {
        var response = sts.getCallerIdentity();
        return new CallerIdentity(response.arn(), response.account());
    }
}
