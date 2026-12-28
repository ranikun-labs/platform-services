package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.DevAiInternalLoginId;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 가입 표식과 서버 생성 로그인 ID의 형식·비교(RPL-673). */
class DevAiSignupMarkerTest {

    @Test
    void issuedMarkerIsWellFormedAndHashesToAFixedLengthValue() {
        String raw = DevAiSignupMarker.issue();
        assertThat(DevAiSignupMarker.wellFormed(raw)).isTrue();
        assertThat(DevAiSignupMarker.hash(raw)).hasSize(64);
    }

    @Test
    void markersAreDistinct() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            assertThat(seen.add(DevAiSignupMarker.issue())).isTrue();
        }
    }

    @Test
    void onlyTheExactMarkerMatchesItsStoredHash() {
        String raw = DevAiSignupMarker.issue();
        String stored = DevAiSignupMarker.hash(raw);
        assertThat(DevAiSignupMarker.matches(stored, raw)).isTrue();
        assertThat(DevAiSignupMarker.matches(stored, DevAiSignupMarker.issue())).isFalse();
        assertThat(DevAiSignupMarker.matches(stored, raw + "A")).isFalse();
        assertThat(DevAiSignupMarker.matches(null, raw)).isFalse();
    }

    @Test
    void malformedMarkersAreRefusedBeforeAnyComparison() {
        assertThat(DevAiSignupMarker.wellFormed(null)).isFalse();
        assertThat(DevAiSignupMarker.wellFormed("")).isFalse();
        assertThat(DevAiSignupMarker.wellFormed("short")).isFalse();
        assertThat(DevAiSignupMarker.wellFormed("with space" + "x".repeat(33))).isFalse();
        assertThat(DevAiSignupMarker.matches(DevAiSignupMarker.hash("short"), "short")).isFalse();
    }

    @Test
    void internalLoginIdIsSixteenLowerAlnumAndPassesTheLoginIdRule() {
        for (int i = 0; i < 200; i++) {
            String id = DevAiInternalLoginId.generate();
            assertThat(id).hasSize(DevAiInternalLoginId.LENGTH).matches("[a-z0-9]{16}");
            assertThat(DevAiLoginId.normalize(id)).contains(id);
        }
    }
}
