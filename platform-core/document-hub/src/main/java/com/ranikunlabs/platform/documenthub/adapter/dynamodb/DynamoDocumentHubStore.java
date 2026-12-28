package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.BodyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CategoryRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.ContentFingerprintRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.DocumentRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.Operation;
import com.ranikunlabs.platform.documenthub.application.port.CreateCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.CreateDocumentCommand;
import com.ranikunlabs.platform.documenthub.application.port.Created;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateGuard;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateIdException;
import com.ranikunlabs.platform.documenthub.application.port.RenameCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.UpdateDocumentCommand;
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
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome;
import com.ranikunlabs.platform.foundation.dynamo.TransactionStoreException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * DynamoDB 문서 허브 저장소. 쓰기 하나가 거래 하나이고, 모든 쓰기가 계정의 사용량 항목을 지난다.
 *
 * <p>쓰기는 세 단계다.
 * <ol>
 *   <li>강한 일관 읽기로 미리 판정한다. 실패할 거래에 쓰기 비용을 쓰지 않기 위해서다.</li>
 *   <li>같은 조건을 건 거래를 보낸다. 최종 판정은 거래 조건이 한다. 여러 조건이 실패하면 앞선 항목만 알 수 있으므로 거래 항목의
 *       순서는 포트에 적힌 오류 순서와 같다.</li>
 *   <li>조건이 실패하면 다시 읽어 원인을 정한다. 그 사이 원인이 사라졌으면 추측하지 않고 일시 오류를 낸다.</li>
 * </ol>
 */
public final class DynamoDocumentHubStore implements DocumentHubStore {

    private static final Logger log = LoggerFactory.getLogger(DynamoDocumentHubStore.class);

    private static final long CONFLICT_RETRY_MILLIS = 50;
    /** 앞선 기록과 부딪힌 생성을 처음부터 다시 판정하는 횟수. */
    private static final int CREATE_ATTEMPTS = 3;
    private static final int COMMITTED = -1;

    private final DynamoDbClient client;
    private final String tableName;
    private final DocumentHubItemReader reader;
    private final DynamoTransactions transactions;

    public DynamoDocumentHubStore(DynamoDbClient client, String tableName) {
        this.client = Objects.requireNonNull(client, "client");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.reader = new DocumentHubItemReader(client, tableName);
        this.transactions = new DynamoTransactions(client, CONFLICT_RETRY_MILLIS);
    }

    // ---- 읽기 ----

    @Override
    public List<Category> findCategories(AccountId accountId) {
        return reader.findCategories(accountId);
    }

    @Override
    public List<Document> findDocuments(AccountId accountId) {
        return reader.findDocuments(accountId);
    }

    @Override
    public Optional<DocumentWithContent> findDocument(AccountId accountId, DocumentId documentId) {
        return reader.findDocument(accountId, documentId);
    }

    @Override
    public StorageUsage findUsage(AccountId accountId) {
        return reader.findUsage(accountId);
    }

    // ---- 카테고리 ----

    @Override
    public Created<Category> createCategory(CreateCategoryCommand command) {
        return orEarlierResult(() -> tryCreateCategory(command), () -> earlierCategory(command));
    }

    private Created<Category> tryCreateCategory(CreateCategoryCommand command) {
        AccountId accountId = command.accountId();
        Category category = command.category();
        String nameHash = DocumentHubItems.nameHash(category.name());
        DocumentHubWrites writes = writes(accountId);
        boolean usageRefused = false;
        for (int attempt = 0; attempt < CREATE_ATTEMPTS; attempt++) {
            Optional<Created<Category>> earlier = earlierCategory(command);
            if (earlier.isPresent()) {
                return earlier.get();
            }
            StorageUsage usage = usageForCreate(accountId);
            usage.requireOpen();
            usage.addCategory(command.limits());
            if (usageRefused) {
                throw unavailable();
            }
            int failed = commit(List.of(
                    writes.keyIsUsed(Operation.CATEGORY_CREATE, command.duplicateGuard(), category.id().value(),
                            category.createdAt()),
                    writes.usageAddsCategory(command.limits()),
                    writes.nameIsTaken(nameHash, category.id()),
                    writes.categoryIsCreated(new CategoryRow(category, nameHash))));
            switch (failed) {
                case COMMITTED -> {
                    return new Created<>(category, false);
                }
                case 0 -> { }
                case 1 -> usageRefused = true;
                case 2 -> throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NAME_CONFLICT);
                default -> throw new DuplicateIdException();
            }
        }
        throw unavailable();
    }

    private Optional<Created<Category>> earlierCategory(CreateCategoryCommand command) {
        return earlierResult(command.accountId(), Operation.CATEGORY_CREATE, command.duplicateGuard(),
                command.category().createdAt(),
                id -> requireCategory(command.accountId(), new CategoryId(id)).category());
    }

    @Override
    public void createDefaultCategory(AccountId accountId, Category category, DocumentHubLimits limits) {
        String nameHash = DocumentHubItems.nameHash(category.name());
        DocumentHubWrites writes = writes(accountId);
        // 첫 쓰기면 빈 사용량을 먼저 만든다. 닫힌 계정이면 아무것도 쓰지 않는다.
        usageForCreate(accountId).requireOpen();
        List<TransactWriteItem> items = List.of(
                writes.usageAddsCategory(limits),
                writes.nameIsTaken(nameHash, category.id()),
                writes.categoryIsCreated(new CategoryRow(category, nameHash)));
        for (int attempt = 0; attempt < CREATE_ATTEMPTS; attempt++) {
            switch (commit(items)) {
                case COMMITTED -> {
                    return;
                }
                case 0 -> {
                    // 사용량 조건이 실패했다. 판정 시점의 값이 아니라 지금 읽은 값으로 닫힘과 한도를 정한다.
                    // 그 사이 카테고리가 줄었으면 한 번 더 쓴다.
                    StorageUsage now = reader.findUsage(accountId);
                    now.requireOpen();
                    if (now.categoryCount() >= limits.maxCategories()) {
                        throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_LIMIT_REACHED);
                    }
                }
                case 1 -> throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NAME_CONFLICT);
                default -> throw new DuplicateIdException();
            }
        }
        throw unavailable();
    }

    @Override
    public Category renameCategory(RenameCategoryCommand command) {
        AccountId accountId = command.accountId();
        CategoryRow current = renamable(command);
        Category renamed = current.category().rename(command.newName(), command.expectedVersion(), command.now());
        String nameHash = DocumentHubItems.nameHash(command.newName());
        DocumentHubWrites writes = writes(accountId);
        List<TransactWriteItem> items = new ArrayList<>(List.of(
                writes.usageIsOpen(),
                writes.categoryIsRenamed(renamed, nameHash, command.expectedVersion())));
        // 이전 이름은 저장된 해시로 놓아준다. 비교용 이름이 그대로면 이미 잡고 있는 이름이다.
        if (!nameHash.equals(current.nameHash())) {
            items.add(writes.nameIsTaken(nameHash, renamed.id()));
            items.add(writes.nameIsReleased(current.nameHash(), renamed.id()));
        }
        switch (commit(items)) {
            case COMMITTED -> {
                return renamed;
            }
            case 0, 1 -> renamable(command);
            case 2 -> throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NAME_CONFLICT);
            default -> logCorrupt();
        }
        throw unavailable();
    }

    private CategoryRow renamable(RenameCategoryCommand command) {
        reader.findUsage(command.accountId()).requireOpen();
        CategoryRow row = requireCategory(command.accountId(), command.categoryId());
        row.category().rename(command.newName(), command.expectedVersion(), command.now());
        return row;
    }

    @Override
    public void deleteCategory(AccountId accountId, CategoryId categoryId, int expectedVersion) {
        CategoryRow current = deletable(accountId, categoryId, expectedVersion);
        DocumentHubWrites writes = writes(accountId);
        switch (commit(List.of(
                writes.usageRemovesCategory(),
                writes.emptyCategoryIsDeleted(categoryId, expectedVersion),
                writes.nameIsReleased(current.nameHash(), categoryId)))) {
            case COMMITTED -> {
                return;
            }
            case 0, 1 -> deletable(accountId, categoryId, expectedVersion);
            default -> logCorrupt();
        }
        throw unavailable();
    }

    private CategoryRow deletable(AccountId accountId, CategoryId categoryId, int expectedVersion) {
        reader.findUsage(accountId).requireOpen();
        CategoryRow row = requireCategory(accountId, categoryId);
        row.category().requireDeletable(expectedVersion);
        return row;
    }

    // ---- 문서 ----

    @Override
    public Created<Document> createDocument(CreateDocumentCommand command) {
        return orEarlierResult(() -> tryCreateDocument(command), () -> earlierDocument(command));
    }

    private Created<Document> tryCreateDocument(CreateDocumentCommand command) {
        AccountId accountId = command.accountId();
        Document document = command.document();
        DuplicateGuard guard = command.duplicateGuard();
        Instant now = document.createdAt();
        DocumentHubWrites writes = writes(accountId);
        boolean usageRefused = false;
        for (int attempt = 0; attempt < CREATE_ATTEMPTS; attempt++) {
            Optional<Created<Document>> earlier = earlierDocument(command);
            if (earlier.isPresent()) {
                return earlier.get();
            }
            StorageUsage usage = usageForCreate(accountId);
            usage.requireOpen();

            Optional<DocumentId> remembered = command.contentFingerprintExpiresAt()
                    .flatMap(ignored -> reader.findContentFingerprint(accountId, guard.fingerprint()))
                    .filter(row -> row.expiresAt().isAfter(now)).map(ContentFingerprintRow::documentId);
            // 만든 뒤 바뀐 문서에는 지금 보낸 내용이 없을 수 있다.
            Optional<Document> same = remembered.flatMap(id -> reader.findDocumentRow(accountId, id))
                    .map(DocumentRow::document).filter(existing -> existing.version() == 1);
            if (same.isPresent()) {
                if (commit(List.of(
                        writes.keyIsUsed(Operation.DOCUMENT_CREATE, guard, same.get().id().value(), now),
                        writes.usageIsOpen(),
                        writes.documentIsUntouched(same.get().id()))) == COMMITTED) {
                    return new Created<>(same.get(), true);
                }
                continue;
            }

            usage.addDocument(document.sizeBytes(), command.limits());
            if (usageRefused) {
                throw unavailable();
            }
            List<TransactWriteItem> items = new ArrayList<>(List.of(
                    writes.keyIsUsed(Operation.DOCUMENT_CREATE, guard, document.id().value(), now),
                    writes.usageAddsDocument(usage, document.sizeBytes(), command.limits()),
                    writes.categoryGainsDocument(document.categoryId()),
                    writes.documentIsCreated(document),
                    writes.bodyIsCreated(document.id(), new BodyRow(command.content().value(), document.version()))));
            command.contentFingerprintExpiresAt().ifPresent(expiresAt -> items.add(writes.contentIsRemembered(
                    guard.fingerprint(), new ContentFingerprintRow(document.id(), expiresAt), remembered, now)));
            switch (commit(items)) {
                case COMMITTED -> {
                    return new Created<>(document, false);
                }
                case 1 -> usageRefused = true;
                case 2 -> throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NOT_FOUND);
                case 3, 4 -> throw new DuplicateIdException();
                default -> { }
            }
        }
        throw unavailable();
    }

    @Override
    public Optional<Created<Document>> replayDocument(AccountId accountId, DuplicateGuard guard, Instant now) {
        return earlierResult(accountId, Operation.DOCUMENT_CREATE, guard, now,
                id -> requireDocument(accountId, new DocumentId(id)).document());
    }

    private Optional<Created<Document>> earlierDocument(CreateDocumentCommand command) {
        return earlierResult(command.accountId(), Operation.DOCUMENT_CREATE, command.duplicateGuard(),
                command.document().createdAt(),
                id -> requireDocument(command.accountId(), new DocumentId(id)).document());
    }

    @Override
    public Document updateDocument(UpdateDocumentCommand command) {
        AccountId accountId = command.accountId();
        Revision revision = revisable(command);
        Document current = revision.current().document();
        Document revised = revision.revised();
        DocumentHubWrites writes = writes(accountId);
        int contentVersion = command.change().content().isPresent()
                ? revised.version() : revision.current().contentVersion();
        boolean moved = !revised.categoryId().equals(current.categoryId());

        List<TransactWriteItem> items = new ArrayList<>(List.of(
                writes.usageResizes(revision.usage(), revised.sizeBytes() - current.sizeBytes(), command.limits()),
                writes.documentIsRevised(revised, contentVersion, command.expectedVersion())));
        if (moved) {
            items.add(writes.categoryGainsDocument(revised.categoryId()));
            items.add(writes.categoryLosesDocument(current.categoryId()));
        }
        command.change().content().ifPresent(content ->
                items.add(writes.bodyIsReplaced(revised.id(), new BodyRow(content.value(), contentVersion))));
        switch (commit(items)) {
            case COMMITTED -> {
                return revised;
            }
            case 0, 1 -> revisable(command);
            case 2 -> throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NOT_FOUND);
            default -> logCorrupt();
        }
        throw unavailable();
    }

    private record Revision(StorageUsage usage, DocumentRow current, Document revised) {
    }

    private Revision revisable(UpdateDocumentCommand command) {
        StorageUsage usage = reader.findUsage(command.accountId());
        usage.requireOpen();
        DocumentRow row = requireDocument(command.accountId(), command.documentId());
        Document revised = row.document().revise(command.change(), command.now());
        if (revised.sizeBytes() > row.document().sizeBytes()) {
            usage.resizeDocument(row.document().sizeBytes(), revised.sizeBytes(), command.limits());
        }
        row.document().requireVersion(command.expectedVersion());
        return new Revision(usage, row, revised);
    }

    @Override
    public void deleteDocument(AccountId accountId, DocumentId documentId, int expectedVersion, Instant deletedAt) {
        Document document = deletable(accountId, documentId, expectedVersion);
        DocumentHubWrites writes = writes(accountId);
        // 지움 표시는 맨 뒤에 둔다. 앞 네 항목의 순서와 취소 사유 해석은 그대로다.
        switch (commit(List.of(
                writes.usageRemovesDocument(document.sizeBytes()),
                writes.documentIsDeleted(documentId, expectedVersion),
                writes.categoryLosesDocument(document.categoryId()),
                writes.bodyIsDeleted(documentId),
                writes.deletionMarkerIsWritten(documentId, deletedAt)))) {
            case COMMITTED -> {
                return;
            }
            case 0, 1 -> deletable(accountId, documentId, expectedVersion);
            default -> logCorrupt();
        }
        throw unavailable();
    }

    private Document deletable(AccountId accountId, DocumentId documentId, int expectedVersion) {
        reader.findUsage(accountId).requireOpen();
        Document document = requireDocument(accountId, documentId).document();
        document.requireVersion(expectedVersion);
        return document;
    }

    // ---- 공통 ----

    private DocumentHubWrites writes(AccountId accountId) {
        return new DocumentHubWrites(tableName, accountId);
    }

    private CategoryRow requireCategory(AccountId accountId, CategoryId categoryId) {
        return reader.findCategoryRow(accountId, categoryId)
                .orElseThrow(() -> new DocumentHubException(DocumentHubErrorCode.CATEGORY_NOT_FOUND));
    }

    private DocumentRow requireDocument(AccountId accountId, DocumentId documentId) {
        return reader.findDocumentRow(accountId, documentId)
                .orElseThrow(() -> new DocumentHubException(DocumentHubErrorCode.DOCUMENT_NOT_FOUND));
    }

    /** 같은 키로 이미 만든 자원의 지금 모습. 기록이 없거나 만료됐으면 비어 있다. */
    private <T> Optional<Created<T>> earlierResult(AccountId accountId, Operation operation, DuplicateGuard guard,
                                                   Instant now, Function<UUID, T> load) {
        return reader.findIdempotency(accountId, operation, guard.keyHash())
                .filter(row -> row.expiresAt().isAfter(now))
                .map(row -> {
                    if (!row.fingerprint().equals(guard.fingerprint())) {
                        throw new DocumentHubException(DocumentHubErrorCode.IDEMPOTENCY_KEY_REUSED);
                    }
                    return new Created<>(load.apply(row.resultId()), true);
                });
    }

    /**
     * 거절하기 전에 같은 키의 결과를 한 번 더 본다. 판정하는 사이 같은 키의 다른 요청이 마지막 자리를 채웠다면
     * 거절이 아니라 그 결과를 돌려줘야 한다.
     */
    private static <T> Created<T> orEarlierResult(Supplier<Created<T>> create, Supplier<Optional<Created<T>>> earlier) {
        try {
            return create.get();
        } catch (DocumentHubException refusal) {
            if (refusal.code() == DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE) {
                throw refusal;
            }
            return earlier.get().orElseThrow(() -> refusal);
        }
    }

    /** 첫 쓰기면 빈 사용량 항목을 먼저 만든다. 개별 한도는 넣지 않는다. */
    private StorageUsage usageForCreate(AccountId accountId) {
        Optional<StorageUsage> stored = reader.findStoredUsage(accountId);
        if (stored.isPresent()) {
            return stored.get();
        }
        try {
            client.putItem(request -> request.tableName(tableName)
                    .item(DocumentHubItems.usage(accountId, StorageUsage.EMPTY))
                    .conditionExpression("attribute_not_exists(" + DocumentHubItems.PK + ")"));
        } catch (ConditionalCheckFailedException exists) {
            // 다른 요청이 먼저 만들었다. 이미 닫혔을 수도 있으므로 다시 읽는다.
            return reader.findUsage(accountId);
        } catch (SdkException failure) {
            log.warn("DOCUMENT_HUB_WRITE_FAILED {}", failure.getClass().getSimpleName());
            throw unavailable();
        }
        return StorageUsage.EMPTY;
    }

    /**
     * 거래를 보내고 실패한 항목의 번호를 돌려준다. 반영됐으면 {@link #COMMITTED}다.
     *
     * <p>응답을 받지 못했으면 같은 요청 토큰으로 한 번 더 보낸다. 이미 반영됐다면 DynamoDB가 다시 쓰지 않고 성공을 돌려준다.
     * 그래도 성공을 확인하지 못하면 반영 여부를 모르는 것이므로 일시 오류로 끝낸다. 이때의 조건 실패는 앞서 보낸
     * 자기 요청 때문일 수 있어 원인으로 쓰지 않는다.
     */
    private int commit(List<TransactWriteItem> items) {
        String token = UUID.randomUUID().toString();
        Outcome outcome;
        try {
            outcome = transactions.executeWithRetry(items, token);
        } catch (TransactionStoreException failure) {
            logWriteFailure(failure);
            if (!mayHaveCommitted(failure.getCause()) || !resend(items, token)) {
                throw unavailable();
            }
            return COMMITTED;
        }
        if (outcome instanceof Committed) {
            return COMMITTED;
        }
        if (outcome instanceof ConditionFailed failed) {
            return failed.index();
        }
        log.info("DOCUMENT_HUB_WRITE_CONTENDED");
        throw unavailable();
    }

    private boolean resend(List<TransactWriteItem> items, String token) {
        try {
            return transactions.executeWithRetry(items, token) instanceof Committed;
        } catch (TransactionStoreException failure) {
            logWriteFailure(failure);
            return false;
        }
    }

    private static boolean mayHaveCommitted(Throwable cause) {
        return cause instanceof SdkClientException
                || cause instanceof AwsServiceException response && response.statusCode() >= 500;
    }

    /** 예외 메시지에는 요청 내용이 섞일 수 있어 종류만 남긴다. */
    private static void logWriteFailure(TransactionStoreException failure) {
        log.warn("DOCUMENT_HUB_WRITE_FAILED {}", failure.getCause().getClass().getSimpleName());
    }

    /** 문서가 속한 카테고리나 카테고리가 잡은 이름이 없다. 정상 동작으로는 생기지 않는다. */
    private static void logCorrupt() {
        log.error("DOCUMENT_HUB_REFERENCE_CORRUPT");
    }

    private static DocumentHubException unavailable() {
        return new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
    }
}
