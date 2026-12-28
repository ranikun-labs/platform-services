package com.ranikunlabs.platform.identity.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * 가입 표식(RPL-673, 계약 §3.10.b). 서버가 만든 로그인 ID로 가입한 요청에만 주는 32바이트 보안 난수다.
 *
 * <p>원문은 가입 응답에서 한 번만 나가고 저장하지 않는다. 저장과 비교는 SHA-256 해시로 한다. 비교는 상수 시간이다.
 * 표식은 이메일 인증을 가입 요청에서 시작한 쪽에만 맞게 해 준다. 표식만으로는 인증되지 않는다(코드와 함께 쓴다).
 */
public final class DevAiSignupMarker {

    /** 원문 바이트 수. 32바이트를 base64url(패딩 없음)로 쓰면 43자다. */
    public static final int RAW_BYTES = 32;
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private DevAiSignupMarker() {
    }

    /** 새 표식 원문. 호출자는 응답에만 쓰고 버린다. */
    public static String issue() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes());
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[RAW_BYTES];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /** 형식이 맞는지만 본다. 맞지 않으면 400이다(계정 여부를 드러내지 않는다). */
    public static boolean wellFormed(String raw) {
        return raw != null && FORMAT.matcher(raw).matches();
    }

    /** 원문의 저장용 해시(소문자 16진수). */
    public static String hash(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** 저장된 해시와 원문이 같은지 상수 시간으로 본다. 형식이 틀리면 거짓이다. */
    public static boolean matches(String storedHash, String raw) {
        if (storedHash == null || !wellFormed(raw)) {
            return false;
        }
        return MessageDigest.isEqual(storedHash.getBytes(StandardCharsets.UTF_8), hash(raw).getBytes(StandardCharsets.UTF_8));
    }
}
