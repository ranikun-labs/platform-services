package com.ranikunlabs.platform.identity.support;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecureTokenGeneratorTest {

    @Test
    void uuidV4HasVersionAndVariantBits() {
        for (int i = 0; i < 1_000; i++) {
            UUID uuid = SecureTokenGenerator.uuidV4();
            assertThat(uuid.version()).isEqualTo(4);
            assertThat(uuid.variant()).isEqualTo(2);
        }
    }

    @Test
    void randomUuidsDoNotCollideInALargeBatch() {
        Set<UUID> seen = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            assertThat(seen.add(SecureTokenGenerator.uuidV4())).isTrue();
        }
    }

    @Test
    void urlTokenIs256BitsUnpaddedBase64Url() {
        String token = SecureTokenGenerator.urlToken();
        assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
        assertThat(Base64.getUrlDecoder().decode(token)).hasSize(32);
        assertThat(SecureTokenGenerator.urlToken()).isNotEqualTo(token);
    }

    @Test
    void usesTheExplicitNonBlockingAlgorithmAndNeverSharesAnInstance() {
        assertThat(SecureTokenGenerator.newRandom().getAlgorithm()).isEqualTo("NativePRNGNonBlocking");
        assertThat(SecureTokenGenerator.newRandom()).isNotSameAs(SecureTokenGenerator.newRandom());
    }

    @Test
    void rejectsNonPositiveLength() {
        assertThatThrownBy(() -> SecureTokenGenerator.bytes(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
