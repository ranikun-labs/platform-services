package com.ranikunlabs.platform.documenthub.adapter.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;

import java.util.List;
import java.util.Locale;

/**
 * 웹과 AI 진입이 함께 쓰는 응답 모양. 앱의 JSON 설정에 따라 달라지지 않도록 시각과 코드는 문자열로 만들어 둔다.
 * Spring이 DEBUG 로그에 응답 객체를 적으므로 제목과 본문이 있는 응답은 {@code toString}을 가린다.
 */
public final class DocumentHubResponses {

    private DocumentHubResponses() {
    }

    public record CategoryResponse(String id, String name, int documentCount, int version, String createdAt,
                                   String updatedAt) {

        public static CategoryResponse from(Category category) {
            return new CategoryResponse(category.id().value().toString(), category.name().value(),
                    category.documentCount(), category.version(), category.createdAt().toString(),
                    category.updatedAt().toString());
        }

        @Override
        public String toString() {
            return "CategoryResponse[redacted]";
        }
    }

    public record CategoryListResponse(List<CategoryResponse> items) {

        public static CategoryListResponse from(List<Category> categories) {
            return new CategoryListResponse(categories.stream().map(CategoryResponse::from).toList());
        }
    }

    public record DocumentSummaryResponse(String id, String title, String categoryId, long sizeBytes, int version,
                                          String source, String createdAt, String updatedAt) {

        public static DocumentSummaryResponse from(Document document) {
            return new DocumentSummaryResponse(document.id().value().toString(), document.title().value(),
                    document.categoryId().value().toString(), document.sizeBytes(), document.version(),
                    lowerCase(document.source()), document.createdAt().toString(), document.updatedAt().toString());
        }

        @Override
        public String toString() {
            return "DocumentSummaryResponse[redacted]";
        }
    }

    /** {@code nextCursor}는 마지막 페이지에서도 null로 보낸다. 앱이 null을 빼도록 설정해도 지킨다. */
    public record DocumentListResponse(List<DocumentSummaryResponse> items,
                                       @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) {

        public static DocumentListResponse from(SearchService.Page page) {
            return new DocumentListResponse(page.items().stream().map(DocumentSummaryResponse::from).toList(),
                    page.nextCursor().orElse(null));
        }
    }

    public record DocumentResponse(DocumentSummaryResponse document, String content) {

        public static DocumentResponse from(DocumentWithContent found) {
            return new DocumentResponse(DocumentSummaryResponse.from(found.document()), found.content());
        }

        @Override
        public String toString() {
            return "DocumentResponse[redacted]";
        }
    }

    public record UsageResponse(int usedPercent, String state, int documentCount, int categoryCount) {

        public static UsageResponse from(UsageService.UsageSummary usage) {
            return new UsageResponse(usage.usedPercent(), lowerCase(usage.state()), usage.documentCount(),
                    usage.categoryCount());
        }
    }

    private static String lowerCase(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
