package com.ranikunlabs.platform.identity.application.port.devai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * refresh 토큰의 저장용 표현. 원문 토큰은 이 타입에 들어가지 않는다(계약 §4.1: 원문 저장·로그 금지).
 *
 * <p>포트와 저장소가 다루는 것은 SHA-256 해시(소문자 hex 64자)뿐이다. 원문은 호출자가 발급 직후 응답으로만 쓰고 버린다.
 * {@link #fromRawToken(String)}은 해시만 계산해 돌려준다.
 */
public record RefreshMaterial(String tokenHash) {

    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");

    public RefreshMaterial {
        if (tokenHash == null || !SHA256_HEX.matcher(tokenHash).matches()) {
            throw new IllegalArgumentException("tokenHash must be a lowercase SHA-256 hex digest");
        }
    }

    /** 원문 토큰에서 해시만 만든다. 원문은 보관하지 않는다. */
    public static RefreshMaterial fromRawToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("raw refresh token must not be blank");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return new RefreshMaterial(HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }

    /** 원문이 없으므로 toString에도 해시만 나온다. */
    @Override
    public String toString() {
        return "RefreshMaterial[tokenHash=" + tokenHash + "]";
    }
}
