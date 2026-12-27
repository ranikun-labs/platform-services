package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.CreateDocumentCommand;
import com.ranikunlabs.platform.documenthub.application.port.Created;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.IdGenerator;
import com.ranikunlabs.platform.documenthub.application.port.UpdateDocumentCommand;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentChange;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.MarkdownContent;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** 문서 조회, 생성, 수정, 이동, 삭제. 웹과 MCP가 같은 규칙을 쓴다. */
public final class DocumentService {

    /** AI가 새 키로 같은 내용을 다시 저장하는 일을 막는 시간. */
    private static final Duration MCP_SAME_CONTENT_WINDOW = Duration.ofMinutes(10);

    private final DocumentHubStore store;
    private final IdGenerator ids;
    private final Clock clock;
    private final DocumentHubLimits limits;

    public DocumentService(DocumentHubStore store, IdGenerator ids, Clock clock, DocumentHubLimits limits) {
        this.store = Objects.requireNonNull(store, "store");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    public DocumentWithContent get(AccountId accountId, DocumentId documentId) {
        Objects.requireNonNull(accountId, "accountId");
        ServiceSupport.require(documentId, "documentId");
        return store.findDocument(accountId, documentId)
                .orElseThrow(() -> new DocumentHubException(DocumentHubErrorCode.DOCUMENT_NOT_FOUND));
    }

    public Created<Document> create(AccountId accountId, NewDocument request, String idempotencyKey) {
        Objects.requireNonNull(accountId, "accountId");
        var title = DisplayText.documentTitle(request.title());
        var categoryId = ServiceSupport.require(request.categoryId(), "categoryId");
        var source = Objects.requireNonNull(request.source(), "source");
        var content = MarkdownContent.of(request.content(), limits);
        var now = ServiceSupport.now(clock);
        var guard = ServiceSupport.duplicateGuard(idempotencyKey, now, "document.create", title.value(),
                categoryId.value().toString(), content.value());
        var sameContentUntil = source == DocumentSource.MCP
                ? Optional.of(now.plus(MCP_SAME_CONTENT_WINDOW)) : Optional.<Instant>empty();
        return ServiceSupport.withFreshIdRetry(() -> store.createDocument(new CreateDocumentCommand(accountId,
                Document.create(new DocumentId(ids.newId()), title, categoryId, content, source, now),
                content, guard, sameContentUntil, limits)));
    }

    /** 보낸 항목만 바꾼다. 카테고리를 보내면 이동이다. 한 번에 여러 항목을 보내도 함께 반영된다. */
    public Document update(AccountId accountId, DocumentId documentId, DocumentEdit edit, int expectedVersion) {
        Objects.requireNonNull(accountId, "accountId");
        ServiceSupport.require(documentId, "documentId");
        ServiceSupport.requireVersion(expectedVersion);
        var change = new DocumentChange(
                Optional.ofNullable(edit.title()).map(DisplayText::documentTitle),
                Optional.ofNullable(edit.categoryId()),
                Optional.ofNullable(edit.content()).map(content -> MarkdownContent.of(content, limits)));
        return store.updateDocument(new UpdateDocumentCommand(accountId, documentId, expectedVersion, change, limits,
                ServiceSupport.now(clock)));
    }

    public void delete(AccountId accountId, DocumentId documentId, int expectedVersion) {
        Objects.requireNonNull(accountId, "accountId");
        ServiceSupport.require(documentId, "documentId");
        var expected = ServiceSupport.requireVersion(expectedVersion);
        store.deleteDocument(accountId, documentId, expected, ServiceSupport.now(clock));
    }

    /** 새 문서 요청. */
    public record NewDocument(String title, CategoryId categoryId, String content, DocumentSource source) {

        @Override
        public String toString() {
            return "NewDocument[redacted]";
        }
    }

    /** 수정 요청. {@code null}인 항목은 바꾸지 않는다. */
    public record DocumentEdit(String title, CategoryId categoryId, String content) {

        @Override
        public String toString() {
            return "DocumentEdit[redacted]";
        }
    }
}
