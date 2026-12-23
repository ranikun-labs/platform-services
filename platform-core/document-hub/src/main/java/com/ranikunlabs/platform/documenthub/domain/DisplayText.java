package com.ranikunlabs.platform.documenthub.domain;

/**
 * 한 줄짜리 표시 글(문서 제목, 카테고리 이름). 앞뒤 공백을 뺀 원문과 비교용 문자열을 함께 갖는다.
 */
public record DisplayText(String value, String normalized) {

    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_CATEGORY_NAME_LENGTH = 50;

    public static DisplayText documentTitle(String raw) {
        return of(raw, MAX_TITLE_LENGTH, "title");
    }

    public static DisplayText categoryName(String raw) {
        return of(raw, MAX_CATEGORY_NAME_LENGTH, "name");
    }

    /** 이 글자가 차지하는 UTF-8 바이트. */
    public long utf8Bytes() {
        return ByteCounter.utf8Bytes(value, "text");
    }

    private static DisplayText of(String raw, int maxLength, String field) {
        if (raw == null) {
            throw DocumentHubException.invalid(field);
        }
        String value = raw.strip();
        ByteCounter.utf8Bytes(value, field);
        String normalized = TitleNormalizer.normalize(value);
        // 정규화하면 비는 이름(줄바꿈 없는 공백만 있는 경우 등)은 화면에서도 비어 보인다.
        if (normalized.isEmpty() || value.codePointCount(0, value.length()) > maxLength
                || value.codePoints().anyMatch(DisplayText::isLineBreakOrControl)) {
            throw DocumentHubException.invalid(field);
        }
        return new DisplayText(value, normalized);
    }

    private static boolean isLineBreakOrControl(int codePoint) {
        return Character.isISOControl(codePoint) || codePoint == 0x2028 || codePoint == 0x2029;
    }

    /** 사용자 입력이 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "DisplayText[redacted]";
    }
}
