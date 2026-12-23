package com.ranikunlabs.platform.documenthub.domain;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 다음 페이지의 시작 위치. 마지막으로 보여 준 문서의 수정 시각과 번호를 담는다.
 *
 * <p>외부 형식은 공백 없는 JSON을 base64url(패딩 없음)로 감싼 문자열이다. 계정 번호는 넣지 않는다.
 * 조작해도 호출한 계정의 자기 목록에서 시작 위치만 바뀐다.
 */
public record DocumentCursor(Instant updatedAt, String documentId) {

    private static final int MAX_LENGTH = 512;
    private static final String FORMAT = "{\"version\":1,\"updatedAtUtc\":\"%s\",\"documentId\":\"%s\",\"filter\":\"%s\"}";
    private static final Pattern SHAPE = Pattern.compile(
            "\\{\"version\":1,\"updatedAtUtc\":\"([0-9T:.+-]+Z)\",\"documentId\":\"([0-9a-f-]{36})\","
                    + "\"filter\":\"([0-9a-f]{64})\"}");

    public static DocumentCursor after(Document last) {
        return new DocumentCursor(last.updatedAt(), last.id().value().toString());
    }

    public String encode(DocumentFilter filter) {
        String json = FORMAT.formatted(updatedAt, documentId, filter.fingerprint());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** 형식이 다르거나, 옛 판이거나, 다른 검색 조건에서 나온 커서는 모두 {@code INVALID_CURSOR}다. */
    public static DocumentCursor decode(String raw, DocumentFilter filter) {
        if (raw.length() > MAX_LENGTH) {
            throw invalid();
        }
        try {
            Matcher matcher = SHAPE.matcher(new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8));
            if (!matcher.matches()) {
                throw invalid();
            }
            DocumentCursor cursor = new DocumentCursor(Instant.parse(matcher.group(1)),
                    UUID.fromString(matcher.group(2)).toString());
            // 다시 만들었을 때 같아야 한다. 검색 조건이 다르거나 표기만 다른 값은 여기서 걸린다.
            if (!cursor.encode(filter).equals(raw)) {
                throw invalid();
            }
            return cursor;
        } catch (IllegalArgumentException | DateTimeException exception) {
            throw invalid();
        }
    }

    /** 최근 수정 순에서 이 위치보다 뒤에 있는 문서인지. */
    public boolean precedes(Document document) {
        int byTime = document.updatedAt().compareTo(updatedAt);
        return byTime < 0 || byTime == 0 && document.id().value().toString().compareTo(documentId) < 0;
    }

    private static DocumentHubException invalid() {
        return new DocumentHubException(DocumentHubErrorCode.INVALID_CURSOR);
    }
}
