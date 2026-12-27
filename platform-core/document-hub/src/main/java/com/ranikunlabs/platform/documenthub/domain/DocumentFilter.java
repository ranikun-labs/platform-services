package com.ranikunlabs.platform.documenthub.domain;

import java.util.Optional;

/** 문서 목록 조건. 제목은 정규화한 검색어가 정규화한 제목 안에 그대로 들어 있을 때 일치한다. */
public record DocumentFilter(Optional<CategoryId> categoryId, Optional<String> normalizedQuery) {

    public static final int MAX_QUERY_LENGTH = 100;

    public static DocumentFilter of(CategoryId categoryId, String rawQuery) {
        return new DocumentFilter(Optional.ofNullable(categoryId),
                Optional.ofNullable(rawQuery).map(DocumentFilter::normalizeQuery));
    }

    public boolean matches(Document document) {
        return categoryId.map(document.categoryId()::equals).orElse(true)
                && normalizedQuery.map(document.title().normalized()::contains).orElse(true);
    }

    /** 커서가 같은 조건에서 나온 것인지 확인하는 값. */
    String fingerprint() {
        return Sha256.hexOf(categoryId.map(id -> id.value().toString()).orElse(""), normalizedQuery.orElse(""));
    }

    private static String normalizeQuery(String raw) {
        String stripped = raw.strip();
        ByteCounter.utf8Bytes(stripped, "query");
        String normalized = TitleNormalizer.normalize(stripped);
        if (normalized.isEmpty() || stripped.codePointCount(0, stripped.length()) > MAX_QUERY_LENGTH) {
            throw DocumentHubException.invalid("query");
        }
        return normalized;
    }

    @Override
    public String toString() {
        return "DocumentFilter[redacted]";
    }
}
