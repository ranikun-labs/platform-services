package com.ranikunlabs.platform.documenthub.domain;

import java.time.Instant;
import java.util.Comparator;

/**
 * 본문을 뺀 문서 정보. 목록과 검색은 이것만 읽는다.
 *
 * @param sizeBytes 제목과 본문의 UTF-8 바이트 합. 용량 계산의 기준이다.
 */
public record Document(DocumentId id, DisplayText title, CategoryId categoryId, long sizeBytes, int version,
                       DocumentSource source, Instant createdAt, Instant updatedAt) {

    /**
     * 최근 수정 순. 시각이 같으면 번호 내림차순이다.
     * {@code UUID.compareTo}는 부호 있는 비교라 글자 순서와 달라서 문자열로 비교한다.
     */
    public static final Comparator<Document> RECENTLY_UPDATED_FIRST =
            Comparator.comparing(Document::updatedAt)
                    .thenComparing(document -> document.id().value().toString())
                    .reversed();

    public static Document create(DocumentId id, DisplayText title, CategoryId categoryId, MarkdownContent content,
                                  DocumentSource source, Instant now) {
        return new Document(id, title, categoryId, title.utf8Bytes() + content.utf8Bytes(), 1, source, now, now);
    }

    /** 바꿀 항목만 반영한 다음 판. 크기도 다시 계산한다. 버전 확인은 하지 않는다. */
    public Document revise(DocumentChange change, Instant now) {
        DisplayText newTitle = change.title().orElse(title);
        long contentBytes = change.content().map(MarkdownContent::utf8Bytes).orElse(sizeBytes - title.utf8Bytes());
        return new Document(id, newTitle, change.categoryId().orElse(categoryId),
                newTitle.utf8Bytes() + contentBytes, version + 1, source, createdAt, now);
    }

    public void requireVersion(int expectedVersion) {
        if (version != expectedVersion) {
            throw new DocumentHubException(DocumentHubErrorCode.VERSION_CONFLICT);
        }
    }

    @Override
    public String toString() {
        return "Document[id=" + id.value() + ", version=" + version + ", sizeBytes=" + sizeBytes + "]";
    }
}
