package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.DevAiLoginId;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DevAiLoginIdTest {

    @Test
    void lowercasesAsciiAndAcceptsTheAgreedAlphabet() {
        assertThat(DevAiLoginId.normalize("Alice.Dev_01-x")).contains("alice.dev_01-x");
        assertThat(DevAiLoginId.normalize("abcd")).contains("abcd");
        assertThat(DevAiLoginId.normalize("a".repeat(32))).isPresent();
    }

    @Test
    void rejectsLengthOutsideFourToThirtyTwo() {
        assertThat(DevAiLoginId.normalize("abc")).isEmpty();
        assertThat(DevAiLoginId.normalize("a".repeat(33))).isEmpty();
        assertThat(DevAiLoginId.normalize(null)).isEmpty();
    }

    @Test
    void rejectsNonAsciiSpacesAndBadSeparators() {
        for (String bad : new String[] {"alicé1", "ａｌｉｃｅ", "ali ce", " alice", "alice ", ".alice", "alice-", "al..ice", "al_-ice", "al@ice", "ali\n"}) {
            assertThat(DevAiLoginId.normalize(bad)).as(bad).isEmpty();
        }
    }
}
