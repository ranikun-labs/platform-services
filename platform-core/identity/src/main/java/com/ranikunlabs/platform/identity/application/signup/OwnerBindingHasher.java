package com.ranikunlabs.platform.identity.application.signup;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import com.ranikunlabs.platform.identity.core.DevAiEmail;

import java.util.HexFormat;
import java.util.Objects;

/**
 * D-5 owner binding: {@code HMAC-SHA256(key, normalized email)} as lowercase hex (contract §3.11.7).
 *
 * <p>The value only binds a signup application to its owner. It is never an authentication credential. The key
 * is injected by configuration, is never logged, and never appears in {@link #toString()}.
 */
public final class OwnerBindingHasher {

    private static final String ALGORITHM = "HmacSHA256";
    private static final int MIN_KEY_BYTES = 32;

    private final byte[] key;

    public OwnerBindingHasher(byte[] key) {
        Objects.requireNonNull(key, "key");
        if (key.length < MIN_KEY_BYTES) {
            throw new IllegalArgumentException("owner binding key must be at least " + MIN_KEY_BYTES + " bytes");
        }
        this.key = key.clone();
    }

    public static OwnerBindingHasher fromText(String keyText) {
        if (keyText == null || keyText.isBlank()) {
            throw new IllegalStateException("platform.identity.shared-signup.owner-hmac-key must be provided");
        }
        byte[] bytes = keyText.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_KEY_BYTES) {
            throw new IllegalStateException(
                    "platform.identity.shared-signup.owner-hmac-key must be at least 32 characters");
        }
        return new OwnerBindingHasher(bytes);
    }

    /** 정규화는 {@link DevAiEmail#normalize} 한 곳에서만 한다(RPL-562). 쓸 수 없는 이메일이면 null. */
    public static String normalizeEmail(String email) {
        return DevAiEmail.normalize(email).orElse(null);
    }

    /** @return lowercase hex, or null when the email cannot be normalized */
    public String bind(String email) {
        String normalized = normalizeEmail(email);
        if (normalized == null) {
            return null;
        }
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is required by the JDK", impossible);
        }
    }

    @Override
    public String toString() {
        return "OwnerBindingHasher[redacted]";
    }
}
