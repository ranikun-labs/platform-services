package com.ranikunlabs.platform.documenthub.domain;

import java.time.Instant;

/**
 * 단일 계층 카테고리.
 *
 * <p>{@code version}은 이름을 바꿀 때만 오른다. 문서가 늘고 줄 때도 올리면, 화면을 연 사이 문서 하나만 생겨도
 * 이름 변경이 충돌한다.
 */
public record Category(CategoryId id, DisplayText name, int documentCount, int version,
                       Instant createdAt, Instant updatedAt) {

    public static Category create(CategoryId id, DisplayText name, Instant now) {
        return new Category(id, name, 0, 1, now, now);
    }

    public Category rename(DisplayText newName, int expectedVersion, Instant now) {
        requireVersion(expectedVersion);
        return new Category(id, newName, documentCount, version + 1, createdAt, now);
    }

    public Category withDocumentCountChangedBy(int delta) {
        return new Category(id, name, Math.addExact(documentCount, delta), version, createdAt, updatedAt);
    }

    public void requireDeletable(int expectedVersion) {
        if (documentCount != 0) {
            throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NOT_EMPTY);
        }
        requireVersion(expectedVersion);
    }

    private void requireVersion(int expectedVersion) {
        if (version != expectedVersion) {
            throw new DocumentHubException(DocumentHubErrorCode.VERSION_CONFLICT);
        }
    }

    @Override
    public String toString() {
        return "Category[id=" + id.value() + ", version=" + version + "]";
    }
}
