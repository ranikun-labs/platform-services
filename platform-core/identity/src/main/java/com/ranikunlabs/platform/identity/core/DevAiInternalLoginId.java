package com.ranikunlabs.platform.identity.core;

import java.security.SecureRandom;

/**
 * 서버가 만드는 내부 로그인 ID(RPL-673, 계약 §3.10.b). 소문자와 숫자 16자를 보안 난수로 고른다.
 * 이메일이나 계정 번호에서 만들지 않는다. 기존 로그인 ID 규칙({@link DevAiLoginId})을 그대로 통과한다.
 */
public final class DevAiInternalLoginId {

    public static final int LENGTH = 16;
    private static final char[] ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private DevAiInternalLoginId() {
    }

    public static String generate() {
        char[] out = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            out[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(out);
    }
}
