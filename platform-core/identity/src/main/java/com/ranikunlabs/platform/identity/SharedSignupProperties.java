package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for shared Identity signup (contract §3.11, RPL-464). Everything is OFF by default.
 *
 * <p>Secrets are injected at runtime only: {@code owner-hmac-key} (D-5 owner binding) and
 * {@code beta-service-secret} (the Beta service credential, D-2). Neither value has a default and neither is
 * ever printed; this class deliberately does not override {@code toString} with field values.
 * {@code expiry-safety-seconds} is the δ in {@code ticket_expires_at > at + δ}. It has no default: the contract's
 * 30 seconds is a candidate until D-9 (clock source and commit gap) is measured.
 */
@ConfigurationProperties(prefix = "platform.identity.shared-signup")
public class SharedSignupProperties {

    private boolean enabled;
    private String ownerHmacKey;
    private String betaServiceSecret;
    private Long expirySafetySeconds;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getOwnerHmacKey() {
        return ownerHmacKey;
    }

    public void setOwnerHmacKey(String ownerHmacKey) {
        this.ownerHmacKey = ownerHmacKey;
    }

    public String getBetaServiceSecret() {
        return betaServiceSecret;
    }

    public void setBetaServiceSecret(String betaServiceSecret) {
        this.betaServiceSecret = betaServiceSecret;
    }

    public Long getExpirySafetySeconds() {
        return expirySafetySeconds;
    }

    public void setExpirySafetySeconds(Long expirySafetySeconds) {
        this.expirySafetySeconds = expirySafetySeconds;
    }

    /** Fails fast when the feature is on and a required value is missing. Values are never echoed. */
    public long requiredExpirySafetySeconds() {
        if (expirySafetySeconds == null) {
            throw new IllegalStateException(
                    "platform.identity.shared-signup.expiry-safety-seconds is required when enabled; it has no default");
        }
        if (expirySafetySeconds < 0) {
            throw new IllegalStateException("platform.identity.shared-signup.expiry-safety-seconds must not be negative");
        }
        return expirySafetySeconds;
    }
}
