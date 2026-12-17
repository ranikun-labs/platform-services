package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.DevAiScope;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * oh-my-ai {@code server/test/oauth-scope-normalize.test.mjs}와 같은 사례를 고정한다(계약 G5: OAuth와 Identity가 같은
 * 함수). 상수는 제안값이라 상수 쪽으로 계산한다. 이 테스트는 core 패키지가 아니라 application에 둔다(ArchUnit이 core 테스트도 검사한다).
 */
class DevAiScopeTest {

    @Test
    void sameSetGivesTheSameStringRegardlessOfOrderAndDuplicates() {
        assertThat(DevAiScope.normalize("b a a")).contains("a b");
        assertThat(DevAiScope.normalize("mcp:write mcp:read")).contains("mcp:read mcp:write");
        // byte order: upper case sorts before lower case
        assertThat(DevAiScope.normalize("B a")).contains("B a");
    }

    @Test
    void ruleViolationsAreRefusedNotRepaired() {
        for (String bad : new String[] {"", " ", "a  b", " a", "a ", "a\tb", "a\nb", "a/b", "\ud55c\uae00", "a,b", "x".repeat(65)}) {
            assertThat(DevAiScope.normalize(bad)).as(bad).isEmpty();
            assertThat(DevAiScope.isCanonical(bad)).isFalse();
        }
        assertThat(DevAiScope.normalize(null)).isEmpty();
        assertThat(DevAiScope.isCanonical(null)).isFalse();
    }

    @Test
    void tokenCountAndByteLimitsFollowTheSingleConstantLocation() {
        String atLimit = IntStream.range(0, DevAiScope.MAX_TOKENS).mapToObj(i -> "t" + i).collect(Collectors.joining(" "));
        String overLimit = IntStream.range(0, DevAiScope.MAX_TOKENS + 1).mapToObj(i -> "t" + i).collect(Collectors.joining(" "));
        assertThat(DevAiScope.normalize(atLimit)).isPresent();
        assertThat(DevAiScope.normalize(overLimit)).isEmpty();
        // five 64-char tokens: 5*64 + 4 separators = 324 bytes, over the 256 limit
        String big = IntStream.range(0, 5).mapToObj(i -> String.valueOf(i).repeat(64)).collect(Collectors.joining(" "));
        assertThat(big.length()).isGreaterThan(DevAiScope.MAX_BYTES);
        assertThat(DevAiScope.normalize(big)).isEmpty();
        // the 64-char token boundary itself is accepted
        assertThat(DevAiScope.normalize("x".repeat(DevAiScope.MAX_TOKEN_LENGTH))).isPresent();
    }

    @Test
    void isCanonicalIsTrueOnlyForAlreadyNormalizedValues() {
        assertThat(DevAiScope.isCanonical("a b")).isTrue();
        assertThat(DevAiScope.isCanonical("b a")).isFalse();
        assertThat(DevAiScope.isCanonical("a a")).isFalse();
    }
}
