package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.DevAiEmail;
import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** 이메일 정규화 단일 규칙 시험(계약 §3.11.7 4번, RPL-562). */
class DevAiEmailTest {

    private static String nfd(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD);
    }

    @Test
    void trimsSurroundingWhitespaceAndLowercases() {
        assertThat(DevAiEmail.normalize("  User@Example.COM \t")).contains("user@example.com");
    }

    @Test
    void decomposedInputIsNfcAndHasTheSameKeyAsComposedInput() {
        String composed = "josé@example.com";
        String decomposed = nfd(composed);
        assertThat(decomposed).isNotEqualTo(composed);
        assertThat(DevAiEmail.normalize(decomposed)).isEqualTo(DevAiEmail.normalize(composed));
        assertThat(DevAiEmail.normalize(nfd("JOSÉ@Example.com"))).contains("josé@example.com");
    }

    @Test
    void compatibilityCharactersWhoseNfkcDiffersFromNfcAreRejected() {
        assertThat(DevAiEmail.normalize("ｕｓｅｒ@example.com")).isEmpty();   // 전각 라틴
        // trim()은 U+0020 이하만 지운다. 끝의 전각 공백(U+3000)은 NFKC 에서 U+0020 으로 바뀌므로 거부된다.
        assertThat(DevAiEmail.normalize("user@example.com\u3000")).isEmpty();
    }

    @Test
    void turkishDefaultLocaleDoesNotChangeTheKey() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(DevAiEmail.normalize("INFO@Example.com")).contains("info@example.com");
            assertThat(DevAiEmail.normalize("ISTANBUL@example.com")).contains("istanbul@example.com");
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void unusableShapesStayRejected() {
        assertThat(DevAiEmail.normalize(null)).isEmpty();
        assertThat(DevAiEmail.normalize("   ")).isEmpty();
        assertThat(DevAiEmail.normalize("a b@example.com")).isEmpty();
        assertThat(DevAiEmail.normalize("a@@example.com")).isEmpty();
    }
}
