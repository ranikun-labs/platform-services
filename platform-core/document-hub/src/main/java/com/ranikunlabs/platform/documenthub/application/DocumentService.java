package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.CreateDocumentCommand;
import com.ranikunlabs.platform.documenthub.application.port.Created;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateGuard;
import com.ranikunlabs.platform.documenthub.application.port.IdGenerator;
import com.ranikunlabs.platform.documenthub.application.port.UpdateDocumentCommand;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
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

    /** 웹 기본 문서함의 이름(작성자 구체화, 계약 §3.1). */
    static final String DEFAULT_LIBRARY_NAME = "내 문서";
    /** 생략 요청의 지문 표시. 카테고리 번호(UUID)와 겹치지 않는다. */
    private static final String OMITTED_CATEGORY = "생략";
    private static final int DEFAULT_LIBRARY_ATTEMPTS = 2;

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
        if (request.categoryId() == null && request.source() == DocumentSource.WEB) {
            return createInDefaultLibrary(accountId, request, idempotencyKey);
        }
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

    /**
     * 웹 문서를 카테고리 없이 저장한다(계약 §3.1). 순서: 앞선 결과 → 닫힌 계정·문서 수·용량 → 기본 문서함 찾기 또는 만들기
     * → 저장. 기본 문서함 이름이 바뀌었거나 지워졌어도 같은 키의 앞선 결과가 먼저다. 내부 카테고리 생성에는 이용자의 키를 쓰지 않는다.
     */
    private Created<Document> createInDefaultLibrary(AccountId accountId, NewDocument request, String idempotencyKey) {
        var title = DisplayText.documentTitle(request.title());
        var content = MarkdownContent.of(request.content(), limits);
        var now = ServiceSupport.now(clock);
        var guard = ServiceSupport.duplicateGuard(idempotencyKey, now, "document.create", title.value(),
                OMITTED_CATEGORY, content.value());
        var earlier = store.replayDocument(accountId, guard, now);
        if (earlier.isPresent()) {
            return earlier.get();
        }
        try {
            return saveInDefaultLibrary(accountId, title, content, guard, now);
        } catch (DocumentHubException refused) {
            if (refused.code() == DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE) {
                throw refused;
            }
            // 업무 거절을 받았다. 같은 키의 요청이 그 사이 저장됐을 수 있으므로 기록을 다시 보고, 있으면 그 결과를 돌려준다.
            var saved = store.replayDocument(accountId, guard, now);
            if (saved.isPresent()) {
                return saved.get();
            }
            throw refused;
        }
    }

    private Created<Document> saveInDefaultLibrary(AccountId accountId, DisplayText title, MarkdownContent content,
                                                   DuplicateGuard guard, Instant now) {
        // 문서 수와 용량이 찼으면 기본 문서함을 만들지 않는다. 이 확인은 완전하지 않아 빈 문서함이 남을 수 있다.
        var usage = store.findUsage(accountId);
        usage.requireOpen();
        usage.addDocument(title.utf8Bytes() + content.utf8Bytes(), limits);
        for (int attempt = 0; attempt < DEFAULT_LIBRARY_ATTEMPTS; attempt++) {
            var categoryId = defaultLibrary(accountId, now);
            try {
                return ServiceSupport.withFreshIdRetry(() -> store.createDocument(new CreateDocumentCommand(accountId,
                        Document.create(new DocumentId(ids.newId()), title, categoryId, content, DocumentSource.WEB, now),
                        content, guard, Optional.empty(), limits)));
            } catch (DocumentHubException refused) {
                // 찾은 뒤 저장 전에 지워졌다. 한 번 더 찾거나 만든다.
                if (refused.code() != DocumentHubErrorCode.CATEGORY_NOT_FOUND) {
                    throw refused;
                }
            }
        }
        throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
    }

    /** 이름이 같은 보통 카테고리를 찾고, 없으면 만든다. 이름이 겹치거나 한도가 찼어도 다시 찾아 있으면 그것을 쓴다. */
    private CategoryId defaultLibrary(AccountId accountId, Instant now) {
        var existing = findDefaultLibrary(accountId);
        if (existing.isPresent()) {
            return existing.get();
        }
        var name = DisplayText.categoryName(DEFAULT_LIBRARY_NAME);
        var id = new CategoryId(ids.newId());
        try {
            store.createDefaultCategory(accountId, Category.create(id, name, now), limits);
            return id;
        } catch (DocumentHubException refused) {
            if (refused.code() != DocumentHubErrorCode.CATEGORY_NAME_CONFLICT
                    && refused.code() != DocumentHubErrorCode.CATEGORY_LIMIT_REACHED) {
                throw refused;
            }
            var again = findDefaultLibrary(accountId);
            if (again.isPresent()) {
                return again.get();
            }
            if (refused.code() == DocumentHubErrorCode.CATEGORY_LIMIT_REACHED) {
                throw refused;
            }
            throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
        }
    }

    private Optional<CategoryId> findDefaultLibrary(AccountId accountId) {
        var normalized = DisplayText.categoryName(DEFAULT_LIBRARY_NAME).normalized();
        return store.findCategories(accountId).stream()
                .filter(category -> category.name().normalized().equals(normalized))
                .map(Category::id)
                .findFirst();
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

    /**
     * 글을 읽어 판단하는 쓰기(고치기, 지우기)가 글의 존재나 버전을 확인하기 전에 부른다. 순서: 쓰기 중단(WRITES_PAUSED)
     * → 닫힌 계정(DOCUMENT_HUB_CLOSED). 계약 §4.7과 §12.1을 따른다. 그래야 중단이나 닫힘 상태에서 글이 있는지,
     * 버전이 맞는지 알 수 없다.
     */
    public void requireWritable(AccountId accountId) {
        Objects.requireNonNull(accountId, "accountId");
        store.requireWritesOpen(accountId);
        store.findUsage(accountId).requireOpen();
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
