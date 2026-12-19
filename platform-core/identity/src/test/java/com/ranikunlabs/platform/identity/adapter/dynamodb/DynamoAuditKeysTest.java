package com.ranikunlabs.platform.identity.adapter.dynamodb;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamoAuditKeysTest {

    @Test
    void auditSortKeyIsPrefixTenDigitEpochSecondsAndUuid() {
        assertThat(DynamoAuditKeys.sk(1_800_000_000L))
                .matches("AUDIT#1800000000#[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    @Test
    void zeroPaddingKeepsLexicalOrderEqualToTimeOrder() {
        assertThat(DynamoAuditKeys.sk(5L)).startsWith("AUDIT#0000000005#");
        String early = DynamoAuditKeys.sk(999_999_999L);
        String late = DynamoAuditKeys.sk(1_000_000_000L);

        assertThat(early).startsWith("AUDIT#0999999999#");
        assertThat(late).startsWith("AUDIT#1000000000#");
        assertThat(early.compareTo(late)).isLessThan(0);
    }

    @Test
    void rejectsANegativeEpoch() {
        assertThatThrownBy(() -> DynamoAuditKeys.sk(-1L)).isInstanceOf(IllegalArgumentException.class);
    }
}
