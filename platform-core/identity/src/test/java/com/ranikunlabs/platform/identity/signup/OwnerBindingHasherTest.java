package com.ranikunlabs.platform.identity.signup;

import com.ranikunlabs.platform.identity.application.signup.OwnerBindingHasher;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OwnerBindingHasherTest {

    // Dummy test-only keys. They are not real secrets.
    private static final String KEY_A = "test-only-dummy-owner-hmac-key-000000";
    private static final String KEY_B = "test-only-dummy-owner-hmac-key-111111";

    @Test
    void sameNormalizedEmailGivesTheSameLowercaseHexAndOtherInputsDiffer() {
        OwnerBindingHasher hasher = OwnerBindingHasher.fromText(KEY_A);

        String bound = hasher.bind("User@Example.TEST");
        assertThat(bound).matches("^[0-9a-f]{64}$");
        assertThat(hasher.bind("  user@example.test ")).isEqualTo(bound);
        assertThat(hasher.bind("other@example.test")).isNotEqualTo(bound);
    }

    @Test
    void theKeyChangesTheValueSoItIsNotAPlainHash() {
        String a = OwnerBindingHasher.fromText(KEY_A).bind("user@example.test");
        String b = OwnerBindingHasher.fromText(KEY_B).bind("user@example.test");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void unusableEmailsAreNotBound() {
        OwnerBindingHasher hasher = OwnerBindingHasher.fromText(KEY_A);
        for (String bad : new String[] {null, "", "  ", "no-at-sign", "@example.test", "user@", "a b@example.test",
                "us\ner@example.test", "a@" + "x".repeat(260)}) {
            assertThat(hasher.bind(bad)).as("bad email %s", bad == null ? "null" : bad.length() + " chars").isNull();
        }
    }

    @Test
    void shortOrMissingKeysAreRejectedWithoutEchoingTheValue() {
        assertThatThrownBy(() -> OwnerBindingHasher.fromText("too-short-key"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("too-short-key");
        assertThatThrownBy(() -> OwnerBindingHasher.fromText(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OwnerBindingHasher(new byte[8])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ownerBindingUsesTheSameNormalizationAsTheDynamoEmailLock() {
        OwnerBindingHasher hasher = OwnerBindingHasher.fromText(KEY_A);
        // NFD 입력은 NFC 입력과 같은 결합값이어야 한다(RPL-562). 예전 NFKC 규칙과 갈라지던 경로다.
        String decomposed = java.text.Normalizer.normalize("José@Example.test", java.text.Normalizer.Form.NFD);
        assertThat(hasher.bind(decomposed)).isEqualTo(hasher.bind("josé@example.test"));
        // NFKC 와 NFC 가 다른 전각 입력은 결합하지 않는다.
        assertThat(hasher.bind("ｕｓｅｒ@example.test")).isNull();
        assertThat(OwnerBindingHasher.normalizeEmail("  User@Example.TEST ")).isEqualTo("user@example.test");
    }

    @Test
    void toStringNeverContainsTheKeyOrAValue() {
        OwnerBindingHasher hasher = new OwnerBindingHasher(KEY_A.getBytes(StandardCharsets.UTF_8));
        assertThat(hasher.toString()).doesNotContain(KEY_A).doesNotContain(hasher.bind("user@example.test"));
    }
}
