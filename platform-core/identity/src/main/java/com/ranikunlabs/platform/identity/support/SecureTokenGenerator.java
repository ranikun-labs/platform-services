package com.ranikunlabs.platform.identity.support;

import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/**
 * 무작위 토큰·UUID 생성기 (YOU-CORE 항목 4, SnapStart 대응).
 *
 * <p>상태가 없다. 호출마다 {@code new SecureRandom()}을 만들어 쓰므로 스냅샷 전에 시드된 값이 복원 뒤에
 * 여러 인스턴스에서 재사용되지 않는다. {@code getInstanceStrong}은 블로킹 위험 때문에 쓰지 않는다.
 * UUID는 {@code UUID.randomUUID()}의 정적 홀더를 피하려고 바이트를 직접 조립한다.
 * 충돌이 나도 보안 사고가 되지 않도록, 호출자는 무작위 키를 항상 {@code attribute_not_exists} 조건으로 쓴다.
 */
public final class SecureTokenGenerator {

    private static final int URL_TOKEN_BYTES = 32;

    /**
     * 알고리즘을 명시한다. 기본값 선택은 JVM·OS마다 달라질 수 있다. NativePRNGNonBlocking은 호출마다 OS 난수원을
     * 읽는다. 없으면 기본값으로 대체하지 않고 실패한다(fail-closed).
     */
    static final String ALGORITHM = "NativePRNGNonBlocking";

    private SecureTokenGenerator() {
    }

    /** 호출마다 새 인스턴스를 만든다. 정적 필드에 두지 않는다(SnapStart 복원 뒤 재사용 방지). */
    static SecureRandom newRandom() {
        try {
            return SecureRandom.getInstance(ALGORITHM);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(ALGORITHM + " SecureRandom is unavailable; refusing to fall back", unavailable);
        }
    }

    public static byte[] bytes(int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive");
        }
        byte[] out = new byte[length];
        newRandom().nextBytes(out);
        return out;
    }

    /** 256비트 base64url(패딩 없음). refresh 원문 등에 쓴다(계약 §4.1, 128비트 이상). */
    public static String urlToken() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(URL_TOKEN_BYTES));
    }

    /** RFC 4122 version 4, variant 10xx 비트를 직접 세운 UUID. */
    public static UUID uuidV4() {
        byte[] b = bytes(16);
        b[6] = (byte) ((b[6] & 0x0f) | 0x40);
        b[8] = (byte) ((b[8] & 0x3f) | 0x80);
        ByteBuffer buffer = ByteBuffer.wrap(b);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
