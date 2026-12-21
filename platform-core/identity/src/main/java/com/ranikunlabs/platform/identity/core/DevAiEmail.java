package com.ranikunlabs.platform.identity.core;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;

/**
 * Dev AI 이메일 정규화의 단일 진입점(계약 §3.11.7 4번, RPL-562). 순서: trim → Unicode NFC → 소문자(Locale.ROOT).
 * NFKC 결과가 NFC 결과와 다르면(전각·호환 문자 등) 잘못된 이메일로 거부한다.
 * 가입 중복 판정 키(EMAIL#)·owner_hmac·Google 연동이 모두 이 메서드를 거치므로 규칙을 바꾸면 HMAC 인덱스 키가 달라진다.
 * 공급자별 규칙(Gmail 점 제거 등)은 적용하지 않는다.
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
        String trimmed = input.trim();
        String nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC);
        if (!Normalizer.normalize(trimmed, Normalizer.Form.NFKC).equals(nfc)) {
            return Optional.empty();
        }
        String value = nfc.toLowerCase(Locale.ROOT);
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
