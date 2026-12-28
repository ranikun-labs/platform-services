package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 시험 전용 저장소. 재시작하면 모두 사라지고 여러 서버가 함께 쓸 수 없다.
 * 운영 산출물에 들어가지 않도록 test 소스에만 둔다({@code DocumentHubArchitectureTest}가 확인한다).
 *
 * <p>계정마다 잠금 하나로 거래를 흉내 낸다. 확인을 모두 마친 뒤에만 상태를 바꾼다.
 */
public final class InMemoryDocumentHubStore implements DocumentHubStore {

    private final Map<AccountId, Account> accounts = new ConcurrentHashMap<>();

    @Override
    public List<Category> findCategories(AccountId accountId) {
        Account account = account(accountId);
        synchronized (account) {
            return List.copyOf(account.categories.values());
        }
    }

    @Override
    public List<Document> findDocuments(AccountId accountId) {
        Account account = account(accountId);
        synchronized (account) {
            return List.copyOf(account.documents.values());
        }
    }

    @Override
    public Optional<DocumentWithContent> findDocument(AccountId accountId, DocumentId documentId) {
        Account account = account(accountId);
        synchronized (account) {
            return Optional.ofNullable(account.documents.get(documentId))
                    .map(document -> new DocumentWithContent(document, account.contents.get(documentId)));
        }
    }

    @Override
    public StorageUsage findUsage(AccountId accountId) {
        Account account = account(accountId);
        synchronized (account) {
            return account.usage;
        }
    }

    @Override
    public Created<Category> createCategory(CreateCategoryCommand command) {
        Account account = account(command.accountId());
        Category category = command.category();
        synchronized (account) {
            var guard = command.duplicateGuard();
            var previous = account.categoryKeys.get(guard.keyHash());
            if (isLive(previous, category.createdAt())) {
                requireSameRequest(previous, guard);
                return new Created<>(account.category(previous.resultId()), true);
            }
            account.usage.requireOpen();
            StorageUsage usage = account.usage.addCategory(command.limits());
            account.requireNameAvailable(category);
            if (account.categories.containsKey(category.id())) {
                throw new DuplicateIdException();
            }
            account.usage = usage;
            account.categories.put(category.id(), category);
            account.categoryKeys.put(guard.keyHash(),
                    new Guarded<>(guard.fingerprint(), category.id(), guard.expiresAt()));
            return new Created<>(category, false);
        }
    }

    @Override
    public void createDefaultCategory(AccountId accountId, Category category, DocumentHubLimits limits) {
        Account account = account(accountId);
        synchronized (account) {
            account.usage.requireOpen();
            StorageUsage usage = account.usage.addCategory(limits);
            account.requireNameAvailable(category);
            account.usage = usage;
            account.categories.put(category.id(), category);
        }
    }

    @Override
    public Optional<Created<Document>> replayDocument(AccountId accountId, DuplicateGuard guard, Instant now) {
        Account account = account(accountId);
        synchronized (account) {
            var previous = account.documentKeys.get(guard.keyHash());
            if (!isLive(previous, now)) {
                return Optional.empty();
            }
            requireSameRequest(previous, guard);
            return Optional.of(new Created<>(account.document(previous.resultId()), true));
        }
    }

    @Override
    public Category renameCategory(RenameCategoryCommand command) {
        Account account = account(command.accountId());
        synchronized (account) {
            account.usage.requireOpen();
            Category renamed = account.category(command.categoryId())
                    .rename(command.newName(), command.expectedVersion(), command.now());
            account.requireNameAvailable(renamed);
            account.categories.put(renamed.id(), renamed);
            return renamed;
        }
    }

    @Override
    public void deleteCategory(AccountId accountId, CategoryId categoryId, int expectedVersion) {
        Account account = account(accountId);
        synchronized (account) {
            account.usage.requireOpen();
            account.category(categoryId).requireDeletable(expectedVersion);
            account.usage = account.usage.removeCategory();
            account.categories.remove(categoryId);
        }
    }

    @Override
    public Created<Document> createDocument(CreateDocumentCommand command) {
        Account account = account(command.accountId());
        Document document = command.document();
        synchronized (account) {
            var guard = command.duplicateGuard();
            var previous = account.documentKeys.get(guard.keyHash());
            if (isLive(previous, document.createdAt())) {
                requireSameRequest(previous, guard);
                return new Created<>(account.document(previous.resultId()), true);
            }
            account.usage.requireOpen();
            if (command.contentFingerprintExpiresAt().isPresent()) {
                var same = account.recentContents.get(guard.fingerprint());
                Document existing = isLive(same, document.createdAt()) ? account.documents.get(same.resultId()) : null;
                // 만든 뒤 바뀐 문서에는 지금 보낸 내용이 없을 수 있다.
                if (existing != null && existing.version() == 1) {
                    account.documentKeys.put(guard.keyHash(),
                            new Guarded<>(guard.fingerprint(), existing.id(), guard.expiresAt()));
                    return new Created<>(existing, true);
                }
            }
            StorageUsage usage = account.usage.addDocument(document.sizeBytes(), command.limits());
            Category category = account.category(document.categoryId());
            if (account.documents.containsKey(document.id())) {
                throw new DuplicateIdException();
            }
            account.usage = usage;
            account.categories.put(category.id(), category.withDocumentCountChangedBy(1));
            account.documents.put(document.id(), document);
            account.contents.put(document.id(), command.content().value());
            account.documentKeys.put(guard.keyHash(),
                    new Guarded<>(guard.fingerprint(), document.id(), guard.expiresAt()));
            command.contentFingerprintExpiresAt().ifPresent(expiresAt -> account.recentContents.put(
                    guard.fingerprint(), new Guarded<>(guard.fingerprint(), document.id(), expiresAt)));
            return new Created<>(document, false);
        }
    }

    @Override
    public Document updateDocument(UpdateDocumentCommand command) {
        Account account = account(command.accountId());
        synchronized (account) {
            account.usage.requireOpen();
            Document current = account.document(command.documentId());
            Document revised = current.revise(command.change(), command.now());
            StorageUsage usage = account.usage.resizeDocument(current.sizeBytes(), revised.sizeBytes(),
                    command.limits());
            current.requireVersion(command.expectedVersion());
            if (!revised.categoryId().equals(current.categoryId())) {
                Category target = account.category(revised.categoryId());
                Category origin = account.category(current.categoryId());
                account.categories.put(origin.id(), origin.withDocumentCountChangedBy(-1));
                account.categories.put(target.id(), target.withDocumentCountChangedBy(1));
            }
            account.usage = usage;
            account.documents.put(revised.id(), revised);
            command.change().content().ifPresent(content -> account.contents.put(revised.id(), content.value()));
            return revised;
        }
    }

    @Override
    public void deleteDocument(AccountId accountId, DocumentId documentId, int expectedVersion, Instant deletedAt) {
        Account account = account(accountId);
        synchronized (account) {
            account.usage.requireOpen();
            Document document = account.document(documentId);
            document.requireVersion(expectedVersion);
            Category category = account.category(document.categoryId());
            account.usage = account.usage.removeDocument(document.sizeBytes());
            account.categories.put(category.id(), category.withDocumentCountChangedBy(-1));
            account.documents.remove(documentId);
            account.contents.remove(documentId);
            // 시험용 흉내. 실제 표시에는 제목과 본문이 없지만 여기서는 시각만 기록한다.
            // 실제 저장소와 같게, 남아 있던 표시는 조건 없이 새 시각으로 덮는다.
            account.deletionMarkers.put(documentId, deletedAt);
        }
    }

    /** 지움 표시가 남았는지 확인하는 시험용 조회. 포트에는 없는 동작이다. */
    public Optional<Instant> deletionMarker(AccountId accountId, DocumentId documentId) {
        Account account = account(accountId);
        synchronized (account) {
            return Optional.ofNullable(account.deletionMarkers.get(documentId));
        }
    }

    /** 이전 실행이 남긴 것처럼 살아 있는 문서 옆에 표시를 미리 둔다. 시험 전용이며 포트에는 없다. */
    public void seedDeletionMarker(AccountId accountId, DocumentId documentId, Instant deletedAt) {
        Account account = account(accountId);
        synchronized (account) {
            account.deletionMarkers.put(documentId, deletedAt);
        }
    }

    /** 계정 삭제 절차가 하는 닫기를 흉내 낸다. 포트에는 없는 동작이다. */
    public void close(AccountId accountId) {
        Account account = account(accountId);
        synchronized (account) {
            StorageUsage usage = account.usage;
            account.usage = new StorageUsage(usage.usedBytes(), usage.documentCount(), usage.categoryCount(), true);
        }
    }

    private Account account(AccountId accountId) {
        return accounts.computeIfAbsent(accountId, ignored -> new Account());
    }

    private static boolean isLive(Guarded<?> guarded, Instant now) {
        return guarded != null && guarded.expiresAt().isAfter(now);
    }

    private static void requireSameRequest(Guarded<?> previous, DuplicateGuard guard) {
        if (!previous.fingerprint().equals(guard.fingerprint())) {
            throw new DocumentHubException(DocumentHubErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
    }

    private record Guarded<I>(String fingerprint, I resultId, Instant expiresAt) {
    }

    private static final class Account {

        private final Map<CategoryId, Category> categories = new HashMap<>();
        private final Map<DocumentId, Document> documents = new HashMap<>();
        private final Map<DocumentId, String> contents = new HashMap<>();
        private final Map<DocumentId, Instant> deletionMarkers = new HashMap<>();
        private final Map<String, Guarded<CategoryId>> categoryKeys = new HashMap<>();
        private final Map<String, Guarded<DocumentId>> documentKeys = new HashMap<>();
        private final Map<String, Guarded<DocumentId>> recentContents = new HashMap<>();
        private StorageUsage usage = StorageUsage.EMPTY;

        private Category category(CategoryId id) {
            return found(categories.get(id), DocumentHubErrorCode.CATEGORY_NOT_FOUND);
        }

        private Document document(DocumentId id) {
            return found(documents.get(id), DocumentHubErrorCode.DOCUMENT_NOT_FOUND);
        }

        private void requireNameAvailable(Category candidate) {
            if (categories.values().stream().anyMatch(other -> !other.id().equals(candidate.id())
                    && other.name().normalized().equals(candidate.name().normalized()))) {
                throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_NAME_CONFLICT);
            }
        }

        private static <T> T found(T value, DocumentHubErrorCode code) {
            if (value == null) {
                throw new DocumentHubException(code);
            }
            return value;
        }
    }
}
