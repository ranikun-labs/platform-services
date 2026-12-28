package com.ranikunlabs.platform.documenthub.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class TextRulesTest {

    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "é", "가나다", "😀", "a\r\nb", "\u07ff\u0800\uffff"})
    void byteCountMatchesTheUtf8Encoder(String text) {
        assertThat(ByteCounter.utf8Bytes(text, "content")).isEqualTo(text.getBytes(StandardCharsets.UTF_8).length);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void unpairedSurrogatesAreRejectedEverywhere(int form) {
        String broken = switch (form) {
            case 0 -> "a\ud83d";
            case 1 -> "\ude00a";
            case 2 -> "\ud83d\ud83d\ude00";
            default -> "\ude00\ud83d";
        };
        assertInvalid("content", () -> MarkdownContent.of(broken, LIMITS));
        assertInvalid("title", () -> DisplayText.documentTitle(broken));
        assertInvalid("name", () -> DisplayText.categoryName(broken));
        assertInvalid("query", () -> DocumentFilter.of(null, broken));
    }

    @Test
    void contentLimitIsMeasuredInBytes() {
        // 102,400 = 3 * 34,133 + 1
        String exact = "가".repeat(34_133) + "a";
        assertThat(MarkdownContent.of(exact, LIMITS).utf8Bytes()).isEqualTo(102_400);
        assertThat(MarkdownContent.of("", LIMITS).utf8Bytes()).isZero();
        var failure = catchThrowableOfType(DocumentHubException.class, () -> MarkdownContent.of(exact + "a", LIMITS));
        assertThat(failure.code()).isEqualTo(DocumentHubErrorCode.DOCUMENT_TOO_LARGE);
    }

    @Test
    void titleIsTrimmedAndMeasuredInCharacters() {
        assertThat(DisplayText.documentTitle("  회의  록 ").value()).isEqualTo("회의  록");
        assertThat(DisplayText.documentTitle("😀".repeat(200)).value()).hasSize(400);
        assertInvalid("title", () -> DisplayText.documentTitle("😀".repeat(201)));
        assertThat(DisplayText.categoryName("가".repeat(50)).value()).hasSize(50);
        assertInvalid("name", () -> DisplayText.categoryName("가".repeat(51)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\u00a0", "\u3000", "a\nb", "a\tb", "a\u0000b", "a\u2028b", "a\u0085b"})
    void blankOrControlTitlesAreRejected(String raw) {
        assertInvalid("title", () -> DisplayText.documentTitle(raw));
    }

    @Test
    void normalizationUnifiesFormsButKeepsTheOriginal() {
        String decomposed = Normalizer.normalize("한글 문서", Normalizer.Form.NFD);
        assertThat(decomposed).isNotEqualTo("한글 문서");
        assertThat(TitleNormalizer.normalize(decomposed)).isEqualTo("한글 문서");
        assertThat(DisplayText.documentTitle(decomposed).value()).isEqualTo(decomposed);
        assertThat(TitleNormalizer.normalize("  ＡＢＣ\u3000 \t def ")).isEqualTo("abc def");
    }

    @Test
    void normalizationDoesNotDependOnTheServerLocale() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"));
            assertThat(TitleNormalizer.normalize("TITLE")).isEqualTo("title");
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void hashSeparatesNeighbouringValues() {
        assertThat(Sha256.hexOf("a", "bc")).isNotEqualTo(Sha256.hexOf("ab", "c"));
    }

    private static void assertInvalid(String field, Runnable action) {
        var failure = catchThrowableOfType(DocumentHubException.class, action::run);
        assertThat(failure).isNotNull();
        assertThat(failure.code()).isEqualTo(DocumentHubErrorCode.INVALID_REQUEST);
        assertThat(failure.field()).contains(field);
    }
}
