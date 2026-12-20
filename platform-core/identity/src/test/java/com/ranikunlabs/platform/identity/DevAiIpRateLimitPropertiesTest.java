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
        assertThat(p.signup().limit()).isEqualTo(5);
        assertThat(p.signup().windowSeconds()).isEqualTo(600L);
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
}
