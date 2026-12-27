package com.ranikunlabs.platform.documenthub.domain;

import java.text.Normalizer;
import java.util.Locale;

/**
 * 검색과 이름 중복 확인에 쓰는 비교용 문자열을 만든다. 사용자가 입력한 원래 글자는 바꾸지 않는다.
 *
 * <p>NFKC, 앞뒤 공백 제거, 연속 공백 한 칸, 소문자 순서다. NFKC 덕분에 자모가 분리된 한글과 전각 글자도 같게 본다.
 */
public final class TitleNormalizer {

    private TitleNormalizer() {
    }

    public static String normalize(String text) {
        String composed = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder result = new StringBuilder(composed.length());
        boolean pendingSpace = false;
        for (int i = 0; i < composed.length(); i++) {
            char c = composed.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                pendingSpace = !result.isEmpty();
                continue;
            }
            if (pendingSpace) {
                result.append(' ');
                pendingSpace = false;
            }
            result.append(c);
        }
        return result.toString().toLowerCase(Locale.ROOT);
    }
}
