package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentCursor;
import com.ranikunlabs.platform.documenthub.domain.DocumentFilter;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 카테고리 필터와 제목 검색. 한 계정의 문서 정보만 읽어 메모리에서 거르고 정렬한다. */
public final class SearchService {

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 50;

    private final DocumentHubStore store;

    public SearchService(DocumentHubStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /** 없는 카테고리나 다른 계정의 카테고리로 거르면 빈 목록이다. */
    public Page search(AccountId accountId, Query query) {
        Objects.requireNonNull(accountId, "accountId");
        int limit = query.limit() == null ? DEFAULT_PAGE_SIZE : query.limit();
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw DocumentHubException.invalid("limit");
        }
        var filter = DocumentFilter.of(query.categoryId(), query.text());
        var cursor = Optional.ofNullable(query.cursor()).map(raw -> DocumentCursor.decode(raw, filter));
        // 다음 페이지가 있는지 알기 위해 한 건 더 본다.
        List<Document> found = store.findDocuments(accountId).stream()
                .filter(filter::matches)
                .filter(document -> cursor.map(position -> position.precedes(document)).orElse(true))
                .sorted(Document.RECENTLY_UPDATED_FIRST)
                .limit(limit + 1L)
                .toList();
        if (found.size() <= limit) {
            return new Page(found, Optional.empty());
        }
        List<Document> items = found.subList(0, limit);
        return new Page(items, Optional.of(DocumentCursor.after(items.getLast()).encode(filter)));
    }

    /** 목록 요청. 모든 항목을 비울 수 있다. */
    public record Query(CategoryId categoryId, String text, Integer limit, String cursor) {

        @Override
        public String toString() {
            return "Query[redacted]";
        }
    }

    /** @param nextCursor 비어 있으면 마지막 페이지 */
    public record Page(List<Document> items, Optional<String> nextCursor) {

        @Override
        public String toString() {
            return "Page[size=" + items.size() + "]";
        }
    }
}
