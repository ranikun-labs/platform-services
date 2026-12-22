package com.ranikunlabs.platform.devaigrant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The revoke executor refuses a target that does not match the effective environment before the context starts.
 * The identity table property is set to a different name, so the check fails before any connection is made.
 */
class SpringRevokeExecutorTargetTest {

    private static final String IDENTITY_TABLE_PROPERTY = "platform.identity.dev-ai-auth.identity-table";

    @AfterEach
    void clearProperties() {
        System.clearProperty(IDENTITY_TABLE_PROPERTY);
    }

    @Test
    void inspectAndRevokeRefuseAMismatchedTargetBeforeTheContextConnectsAnywhere() {
        System.setProperty(IDENTITY_TABLE_PROPERTY, "not-the-dev-identity-table");
        SpringRevokeExecutor executor = new SpringRevokeExecutor();

        assertThatThrownBy(() -> executor.inspect(UUID.randomUUID(), DevAiGrantCommandTest.TARGET))
                .isInstanceOf(TargetMismatchException.class);
        assertThatThrownBy(() -> executor.revoke(UUID.randomUUID(),
                "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/s", "사유", DevAiGrantCommandTest.TARGET))
                .isInstanceOf(TargetMismatchException.class);
    }
}
