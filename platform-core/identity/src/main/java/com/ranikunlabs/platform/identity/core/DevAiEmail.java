package com.ranikunlabs.platform.identity.core;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;

/**
 * Dev AI 이메일 정규화. 규칙은 기존 가입 어댑터와 같다: trim, NFC, 소문자(Locale.ROOT).
 * 공급자별 규칙(Gmail 점 제거 등)은 적용하지 않는다. 정규화 규칙의 최종값은 UNKNOWN(Owner 확인)이고,
 * 바꾸면 HMAC 인덱스 키가 달라지므로 변경에는 이전 작업이 필요하다.
 *
 * <p>형식 검사는 최소한이다(공백 없음, '@' 하나, 양쪽 비어 있지 않음, 254자 이하). 도달 가능성은 인증 코드가 증명한다.
 */
public final class DevAiEmail {

    public static final int MAX_LENGTH = 254;

    private DevAiEmail() {
    }

    public static Optional<String> normalize(String input) {
        if (input == null) {
            return Optional.empty();
        }
        String value = Normalizer.normalize(input.trim(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        if (value.isEmpty() || value.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        int at = value.indexOf('@');
        if (at <= 0 || at != value.lastIndexOf('@') || at == value.length() - 1) {
            return Optional.empty();
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i)) || Character.isISOControl(value.charAt(i))) {
                return Optional.empty();
            }
        }
        return Optional.of(value);
    }
}
