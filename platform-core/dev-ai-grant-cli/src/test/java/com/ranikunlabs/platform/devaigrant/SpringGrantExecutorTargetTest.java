package com.ranikunlabs.platform.devaigrant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Shows that the Spring executor refuses a non-DEV Aurora target before the context connects to anything.
 * No database or AWS endpoint runs in this test. If the check were not wired, the context would fail with a
 * different error, so the expected exception type is the proof that the listener ran first.
 */
class SpringGrantExecutorTargetTest {

    private static final TrustedDevTarget TARGET = new TrustedDevTarget(
            "123456789012",
            Set.of("arn:aws:sts::123456789012:assumed-role/dev-ai-operator"),
            "ap-northeast-2",
            "dev-aurora.cluster-test.ap-northeast-2.rds.amazonaws.com",
            "identity",
            "dev-account-status",
            "dev-handoff",
            null);

    @AfterEach
    void clearProperties() {
        System.clearProperty("platform.identity.datasource.url");
    }

    @Test
    void auroraUrlOutsideTheDevTargetIsRefusedBeforeTheContextStarts() {
        // Declares a non-DEV cluster through a system property, which is part of the effective Spring environment.
        System.setProperty("platform.identity.datasource.url", "jdbc:postgresql://prod-aurora.example.internal:5432/identity");

        assertThatThrownBy(() -> new SpringGrantExecutor().grant(UUID.randomUUID(), "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/s", TARGET, StoreMode.JPA))
                .isInstanceOf(TargetMismatchException.class)
                .hasMessageContaining("호스트");
    }
}
