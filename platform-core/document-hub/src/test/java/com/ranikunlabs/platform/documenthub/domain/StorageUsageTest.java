package com.ranikunlabs.platform.documenthub.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorageUsageTest {

    @ParameterizedTest
    @CsvSource({
            "0,          0,   EMPTY",
            "1,          0,   NORMAL",
            "104857,     0,   NORMAL",
            "104858,     1,   NORMAL",
            "9437183,    89,  NORMAL",
            "9437184,    90,  NEAR_LIMIT",
            "10485759,   99,  NEAR_LIMIT",
            "10485760,   100, FULL",
            "20971520,   100, FULL"})
    void percentIsFlooredAndNeverShowsFullEarly(long usedBytes, int percent, UsageState state) {
        var usage = new StorageUsage(usedBytes, 1, 1, false);
        assertThat(usage.usedPercent(DocumentHubLimits.DEFAULT)).isEqualTo(percent);
        assertThat(usage.state(DocumentHubLimits.DEFAULT)).isEqualTo(state);
    }

    @Test
    void ownLimitReplacesTheDefaultAndSurvivesEveryChange() {
        var usage = new StorageUsage(90, 1, 1, false, OptionalLong.of(100));
        assertThat(usage.usedPercent(DocumentHubLimits.DEFAULT)).isEqualTo(90);
        assertThat(usage.state(DocumentHubLimits.DEFAULT)).isEqualTo(UsageState.NEAR_LIMIT);
        assertThatThrownBy(() -> usage.addDocument(11, DocumentHubLimits.DEFAULT))
                .isInstanceOf(DocumentHubException.class).hasMessage("STORAGE_QUOTA_EXCEEDED");
        assertThat(usage.addDocument(10, DocumentHubLimits.DEFAULT).resizeDocument(10, 5, DocumentHubLimits.DEFAULT)
                .removeDocument(5).addCategory(DocumentHubLimits.DEFAULT).removeCategory()).isEqualTo(usage);
        assertThatThrownBy(() -> new StorageUsage(0, 0, 0, false, OptionalLong.of(0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultLimitsMatchTheProductDecision() {
        assertThat(DocumentHubLimits.DEFAULT).isEqualTo(new DocumentHubLimits(10_485_760, 30, 200, 102_400));
        assertThatThrownBy(() -> new DocumentHubLimits(0, 1, 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
