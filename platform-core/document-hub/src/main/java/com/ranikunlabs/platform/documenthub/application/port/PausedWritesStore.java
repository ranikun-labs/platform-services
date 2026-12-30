package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 쓰기가 일시 중단된 상태의 저장소. 모든 쓰기를 DynamoDB에 닿기 전에 {@code WRITES_PAUSED}로 거부하고,
 * 읽기만 원래 저장소에 넘긴다. 웹과 AI 진입이 같은 저장소를 쓰므로 한 곳에서 두 진입을 함께 막는다.
 *
 * <p>쓰기 메서드를 포트에 더하면 {@code PausedWritesStoreTest}가 이 클래스에서 빠진 것을 잡는다.
 */
public final class PausedWritesStore implements DocumentHubStore {

    private final DocumentHubStore reads;

    public PausedWritesStore(DocumentHubStore reads) {
        this.reads = Objects.requireNonNull(reads, "reads");
    }

    @Override
    public List<Category> findCategories(AccountId accountId) {
        return reads.findCategories(accountId);
    }

    @Override
    public List<Document> findDocuments(AccountId accountId) {
        return reads.findDocuments(accountId);
    }

    @Override
    public Optional<DocumentWithContent> findDocument(AccountId accountId, DocumentId documentId) {
        return reads.findDocument(accountId, documentId);
    }

    @Override
    public StorageUsage findUsage(AccountId accountId) {
        return reads.findUsage(accountId);
    }

    @Override
    public Created<Category> createCategory(CreateCategoryCommand command) {
        throw paused();
    }

    @Override
    public Category renameCategory(RenameCategoryCommand command) {
        throw paused();
    }

    @Override
    public void deleteCategory(AccountId accountId, CategoryId categoryId, int expectedVersion) {
        throw paused();
    }

    @Override
    public Created<Document> createDocument(CreateDocumentCommand command) {
        throw paused();
    }

    @Override
    public Document updateDocument(UpdateDocumentCommand command) {
        throw paused();
    }

    @Override
    public void deleteDocument(AccountId accountId, DocumentId documentId, int expectedVersion, Instant deletedAt) {
        throw paused();
    }

    /** 재전송 확인도 쓰기 경로로 본다. 번호를 적은 요청과 똑같이 중단 중에는 거부한다. */
    @Override
    public Optional<Created<Document>> replayDocument(AccountId accountId, DuplicateGuard guard, Instant now) {
        throw paused();
    }

    @Override
    public void createDefaultCategory(AccountId accountId, Category category, DocumentHubLimits limits) {
        throw paused();
    }

    @Override
    public void requireWritesOpen(AccountId accountId) {
        throw paused();
    }

    private static DocumentHubException paused() {
        return new DocumentHubException(DocumentHubErrorCode.WRITES_PAUSED);
    }
}
