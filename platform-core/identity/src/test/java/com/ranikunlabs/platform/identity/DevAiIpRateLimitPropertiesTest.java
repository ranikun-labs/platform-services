package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DevAiIpRateLimitPropertiesTest {

    @Test
    void defaultsAreOnWithContractCodeDefaults() {
        DevAiIpRateLimitProperties p = new DevAiIpRateLimitProperties(null, null, null, null, null, null, null, null, null);

        assertThat(p.enabled()).isTrue();
        assertThat(p.login().limit()).isEqualTo(20);
        assertThat(p.login().windowSeconds()).isEqualTo(60L);
        assertThat(p.signup().limit()).isEqualTo(30);
        assertThat(p.signup().windowSeconds()).isEqualTo(600L);
        assertThat(p.verifyRequest().limit()).isEqualTo(30);
        assertThat(p.verifyRequest().windowSeconds()).isEqualTo(600L);
        assertThat(p.consent().limit()).isEqualTo(30);
        assertThat(p.refresh().limit()).isEqualTo(60);
        assertThat(p.requireClientIp()).isFalse();
    }

    @Test
    void partialOverrideKeepsDefaultWindow() {
        DevAiIpRateLimitProperties p = new DevAiIpRateLimitProperties(false,
                new DevAiIpRateLimitProperties.Limit(7, null), null, null, null, null, null, null, null);

        assertThat(p.enabled()).isFalse();
        assertThat(p.login().limit()).isEqualTo(7);
        assertThat(p.login().windowSeconds()).isEqualTo(60L);
    }

    @Test
    void zeroLimitOrWindowIsRejectedBecauseItWouldRemoveTheLimit() {
        assertThatThrownBy(() -> new DevAiIpRateLimitProperties(true,
                new DevAiIpRateLimitProperties.Limit(0, 60L), null, null, null, null, null, null, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new DevAiIpRateLimitProperties(true,
                new DevAiIpRateLimitProperties.Limit(5, 0L), null, null, null, null, null, null, null))
                .isInstanceOf(IllegalStateException.class);
    }

    /** 운영 문서에 적은 환경 변수 이름으로 바뀌는지 본다. */
    @Test
    void theDocumentedEnvironmentNamesChangeTheSignupAndCodeRequestLimits() {
        var environment = new org.springframework.core.env.StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.SystemEnvironmentPropertySource(
                "test-" + org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, java.util.Map.of(
                "PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_SIGNUP_LIMIT", "7",
                "PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_SIGNUP_WINDOWSECONDS", "70",
                "PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_VERIFYREQUEST_LIMIT", "8",
                "PLATFORM_IDENTITY_DEVAIAUTH_IPRATELIMIT_VERIFYREQUEST_WINDOWSECONDS", "80")));
        DevAiIpRateLimitProperties p = org.springframework.boot.context.properties.bind.Binder.get(environment)
                .bind("platform.identity.dev-ai-auth.ip-rate-limit", DevAiIpRateLimitProperties.class).get();

        assertThat(p.signup()).isEqualTo(new DevAiIpRateLimitProperties.Limit(7, 70L));
        assertThat(p.verifyRequest()).isEqualTo(new DevAiIpRateLimitProperties.Limit(8, 80L));
    }
}
