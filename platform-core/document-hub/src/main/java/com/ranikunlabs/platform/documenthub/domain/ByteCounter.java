package com.ranikunlabs.platform.documenthub.domain;

/** 저장 용량의 기준인 UTF-8 바이트 수를 센다. 줄바꿈을 포함해 받은 그대로 센다. */
public final class ByteCounter {

    private ByteCounter() {
    }

    /**
     * @param field 오류에 적을 항목 이름
     * @throws DocumentHubException 짝이 없는 대리 문자가 있을 때. 그대로 저장하면 다른 글자로 바뀐다.
     */
    public static long utf8Bytes(String text, String field) {
        long bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (!Character.isSurrogate(c)) {
                bytes += 3;
            } else if (Character.isHighSurrogate(c) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                throw DocumentHubException.invalid(field);
            }
        }
        return bytes;
    }
}
