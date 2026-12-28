package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.application.port.CreateCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.CreateDocumentCommand;
import com.ranikunlabs.platform.documenthub.application.port.Created;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateGuard;
import com.ranikunlabs.platform.documenthub.application.port.RenameCategoryCommand;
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
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_NOT_EMPTY;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_NOT_FOUND;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_HUB_CLOSED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_NOT_FOUND;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.STORAGE_QUOTA_EXCEEDED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.VERSION_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 계약 시험이 다루지 않는 DynamoDB 고유의 상황을 실제 엔진에서 확인한다. 미리 읽기가 통과한 뒤 상태가 바뀌는 경우, 응답을 잃은 경우,
 * 저장된 항목이 깨진 경우다.
 */
@Tag("real-engine")
class DynamoDocumentHubStoreIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05.678Z");
    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final DynamoDocumentHubStore store = store((operation, request, engine) -> engine.call());

    // ---- 읽은 뒤 거래 전에 상태가 바뀜: 마지막 판정은 거래 조건이 한다 ----

    @Test
    void spaceTakenAfterTheCheckIsNotExceeded() {
        CategoryId category = category("메모");
        var limits = limits(15, 200);
        var late = storeAfterChecks(() -> store.createDocument(create(category, "t", "123456789", "first", limits)));

        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> late.createDocument(create(category, "t", "123456789", "late", limits)));
        assertThat(store.findUsage(account).usedBytes()).isEqualTo(10);
        assertConsistent();
    }

    @Test
    void lastDocumentSlotTakenAfterTheCheckIsNotExceeded() {
        CategoryId category = category("메모");
        var limits = limits(1_000, 1);
        var late = storeAfterChecks(() -> store.createDocument(create(category, "t", "", "first", limits)));

        assertFails(DOCUMENT_LIMIT_REACHED, () -> late.createDocument(create(category, "t", "", "late", limits)));
        assertConsistent();
    }

    @Test
    void lastCategorySlotTakenAfterTheCheckIsNotExceeded() {
        var limits = new DocumentHubLimits(1_000, 1, 1, 100);
        var late = storeAfterChecks(() -> store.createCategory(createCategory("먼저", "first", limits)));

        assertFails(CATEGORY_LIMIT_REACHED, () -> late.createCategory(createCategory("나중", "late", limits)));
        assertConsistent();
    }

    @Test
    void growthAfterTheCheckIsNotExceeded() {
        CategoryId category = category("메모");
        Document document = store.createDocument(create(category, "t", "1", "k", LIMITS)).value();
        var limits = limits(15, 200);
        var late = storeAfterChecks(() -> store.createDocument(create(category, "t", "123456789", "first", limits)));

        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> late.updateDocument(update(document.id(), 1, content("123456789"), limits)));
        assertConsistent();
    }

    @Test
    void editAfterTheCheckIsNotOverwritten() {
        Document document = document("원본");
        Runnable edit = () -> store.updateDocument(update(document.id(), 1, content("먼저"), LIMITS));

        assertFails(VERSION_CONFLICT, () -> storeAfterChecks(edit)
                .updateDocument(update(document.id(), 1, content("늦음"), LIMITS)));
        assertFails(VERSION_CONFLICT, () -> storeAfterChecks(() ->
                store.updateDocument(update(document.id(), 2, content("둘째"), LIMITS)))
                .deleteDocument(account, document.id(), 2, NOW));
        assertThat(store.findDocument(account, document.id()).orElseThrow().content()).isEqualTo("둘째");
        assertConsistent();
    }

    @Test
    void deletionAfterTheCheckIsReportedAsNotFound() {
        Document first = document("a");
        assertFails(DOCUMENT_NOT_FOUND, () -> storeAfterChecks(() -> store.deleteDocument(account, first.id(), 1, NOW))
                .updateDocument(update(first.id(), 1, content("늦음"), LIMITS)));
        Document second = store.createDocument(create(first.categoryId(), "t", "b", "k2", LIMITS)).value();
        assertFails(DOCUMENT_NOT_FOUND, () -> storeAfterChecks(() -> store.deleteDocument(account, second.id(), 1, NOW))
                .deleteDocument(account, second.id(), 1, NOW));
        assertThat(store.findUsage(account)).isEqualTo(new StorageUsage(0, 0, 1, false));
        assertConsistent();
    }

    // ---- 지움 표시(계약 §10.1). Docker가 필요하므로 로컬에서는 실행하지 않고 CI에서 확인한다. ----

    @Test
    void deletionLeavesExactlyOneMarkerInTheSameTransaction() {
        Document document = document("지울 본문");
        store.deleteDocument(account, document.id(), 1, NOW);

        assertThat(LocalDocumentHubTable.get(DocumentHubItems.deletionMarkerKey(account, document.id())))
                .isEqualTo(DocumentHubItems.deletionMarker(account, document.id(), NOW));
        assertThat(markers(account)).hasSize(1);
        assertThat(store.findDocuments(account)).isEmpty();
        assertThat(store.findUsage(account)).isEqualTo(new StorageUsage(0, 0, 1, false));
        assertConsistent();
    }

    @Test
    void repeatedDeletionKeepsTheFirstMarkerTime() {
        Document document = document("b");
        store.deleteDocument(account, document.id(), 1, NOW);
        assertFails(DOCUMENT_NOT_FOUND, () -> store.deleteDocument(account, document.id(), 1, NOW.plusSeconds(60)));

        assertThat(LocalDocumentHubTable.get(DocumentHubItems.deletionMarkerKey(account, document.id())))
                .isEqualTo(DocumentHubItems.deletionMarker(account, document.id(), NOW));
        assertThat(markers(account)).hasSize(1);
    }

    @Test
    void failedDeletionLeavesNoMarker() {
        Document document = document("b");
        assertFails(VERSION_CONFLICT, () -> storeAfterChecks(() -> store.updateDocument(
                update(document.id(), 1, content("늦은 수정"), LIMITS)))
                .deleteDocument(account, document.id(), 1, NOW));

        assertThat(markers(account)).isEmpty();
        assertThat(store.findDocument(account, document.id())).isPresent();
        assertConsistent();
    }

    @Test
    void anotherAccountsDeletionLeavesNoMarker() {
        Document document = document("b");
        AccountId stranger = new AccountId(UUID.randomUUID());
        assertFails(DOCUMENT_NOT_FOUND, () -> store.deleteDocument(stranger, document.id(), 1, NOW));

        assertThat(markers(account)).isEmpty();
        assertThat(markers(stranger)).isEmpty();
    }

    private static List<Map<String, AttributeValue>> markers(AccountId owner) {
        return LocalDocumentHubTable.items(owner).stream()
                .filter(item -> item.get("sk").s().startsWith("DEL#")).toList();
    }

    @Test
    void categoryDeletedAfterTheCheckGetsNoDocument() {
        Document document = document("b");
        CategoryId target = category("지울 곳");
        assertFails(CATEGORY_NOT_FOUND, () -> storeAfterChecks(() -> store.deleteCategory(account, target, 1))
                .updateDocument(update(document.id(), 1, move(target), LIMITS)));
        CategoryId another = category("지울 곳");
        assertFails(CATEGORY_NOT_FOUND, () -> storeAfterChecks(() -> store.deleteCategory(account, another, 1))
                .createDocument(create(another, "t", "b", "late", LIMITS)));
        assertConsistent();
    }

    @Test
    void categoryFilledAfterTheCheckIsNotDeleted() {
        CategoryId category = category("메모");
        assertFails(CATEGORY_NOT_EMPTY, () -> storeAfterChecks(() ->
                store.createDocument(create(category, "t", "b", "k", LIMITS))).deleteCategory(account, category, 1));
        assertConsistent();
    }

    @Test
    void categoryRenamedAfterTheCheckKeepsTheFirstName() {
        CategoryId category = category("메모");
        assertFails(VERSION_CONFLICT, () -> storeAfterChecks(() -> store.renameCategory(rename(category, 1, "먼저")))
                .renameCategory(rename(category, 1, "나중")));
        assertFails(VERSION_CONFLICT, () -> storeAfterChecks(() -> store.renameCategory(rename(category, 2, "셋째")))
                .deleteCategory(account, category, 2));
        assertThat(store.findCategories(account)).singleElement()
                .satisfies(row -> assertThat(row.name().value()).isEqualTo("셋째"));
        assertConsistent();
    }

    @Test
    void renameKeepsDocumentsAddedMeanwhile() {
        CategoryId category = category("메모");
        storeAfterChecks(() -> store.createDocument(create(category, "t", "b", "k", LIMITS)))
                .renameCategory(rename(category, 1, "새 이름"));
        assertThat(store.findCategories(account).getFirst().documentCount()).isEqualTo(1);
        assertConsistent();
    }

    @Test
    void accountClosedAfterTheCheckRejectsEveryWrite() {
        Document document = document("b");
        CategoryId empty = category("빈 곳");
        store.createDocument(createSame(account, document.categoryId(), "같은 글", "first"));
        List<Write> writes = List.of(
                late -> late.createCategory(createCategory("새것", "n", LIMITS)),
                late -> late.renameCategory(rename(empty, 1, "새것")),
                late -> late.deleteCategory(account, empty, 1),
                late -> late.createDocument(create(empty, "t", "b", "n", LIMITS)),
                late -> late.createDocument(createSame(account, document.categoryId(), "같은 글", "n")),
                late -> late.updateDocument(update(document.id(), 1, content("늘어난 내용"), LIMITS)),
                late -> late.updateDocument(update(document.id(), 1, content(""), LIMITS)),
                late -> late.updateDocument(update(document.id(), 1, move(empty), LIMITS)),
                late -> late.deleteDocument(account, document.id(), 1, NOW));
        for (Write write : writes) {
            LocalDocumentHubTable.set(DocumentHubItems.usageKey(account), "status", AttributeValue.fromS("OPEN"));
            var before = LocalDocumentHubTable.items(account).size();
            var late = storeAfterChecks(() -> LocalDocumentHubTable.close(account));
            assertFails(DOCUMENT_HUB_CLOSED, () -> write.on(late));
            assertThat(LocalDocumentHubTable.items(account)).hasSize(before);
        }
        assertThat(store.findDocument(account, document.id())).isPresent();
        assertConsistent();
    }

    @Test
    void lastSlotTakenByTheSameKeyIsThatResultNotARefusal() {
        CategoryId category = category("메모");
        var limits = limits(1_000, 1);
        var request = create(category, "t", "b", "same", limits);
        // 키 기록을 읽은 직후, 사용량을 읽기 전에 같은 키의 요청이 먼저 끝난다.
        AtomicBoolean done = new AtomicBoolean();
        List<Created<Document>> first = new ArrayList<>();
        var late = store((operation, read, engine) -> {
            Object result = engine.call();
            if (done.compareAndSet(false, true)) {
                first.add(store.createDocument(create(category, "t", "b", "same", limits)));
            }
            return result;
        });

        assertThat(late.createDocument(request)).isEqualTo(new Created<>(first.getFirst().value(), true));
        assertConsistent();
    }

    /** 다시 읽었을 때 거절할 이유가 없으면 추측하지 않는다. */
    @Test
    void causeThatDisappearedIsTemporary() {
        CategoryId category = category("메모");
        Document full = store.createDocument(create(category, "t", "123456789", "full", LIMITS)).value();
        LocalDocumentHubTable.set(DocumentHubItems.usageKey(account), "usedBytes", AttributeValue.fromN("0"));
        AtomicInteger transactions = new AtomicInteger();
        var late = store((operation, request, engine) -> {
            if (!operation.equals("transactWriteItems") || transactions.incrementAndGet() > 1) {
                return engine.call();
            }
            // 거래가 도착할 때만 공간이 차 있고, 다시 읽을 때는 비어 있다.
            LocalDocumentHubTable.set(DocumentHubItems.usageKey(account), "usedBytes", AttributeValue.fromN("10"));
            try {
                return engine.call();
            } finally {
                LocalDocumentHubTable.set(DocumentHubItems.usageKey(account), "usedBytes", AttributeValue.fromN("0"));
            }
        });

        assertFails(TEMPORARILY_UNAVAILABLE,
                () -> late.createDocument(create(category, "t", "123456789", "late", limits(15, 200))));
        assertThat(transactions).hasValue(1);
        assertThat(store.findDocuments(account)).containsExactly(full);
    }

    @Test
    void knownStaleVersionSendsNoTransaction() {
        Document document = document("b");
        AtomicInteger transactions = new AtomicInteger();
        var counted = store((operation, request, engine) -> {
            transactions.addAndGet(operation.equals("transactWriteItems") ? 1 : 0);
            return engine.call();
        });
        assertFails(VERSION_CONFLICT, () -> counted.updateDocument(update(document.id(), 2, content("x"), LIMITS)));
        assertFails(VERSION_CONFLICT, () -> counted.deleteDocument(account, document.id(), 2, NOW));
        assertFails(VERSION_CONFLICT, () -> counted.renameCategory(rename(document.categoryId(), 2, "x")));
        assertThat(transactions).hasValue(0);
    }

    // ---- 응답을 잃음 ----

    /** 거래는 반영됐는데 응답이 한 번 또는 끝까지 오지 않는다. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void lostResponsesOfCreateTakeEffectOnce(int losses) {
        CategoryId category = category("메모");
        var command = create(category, "t", "b", "k", LIMITS);
        settlesUnlessTheResendIsLostToo(losses, () -> losing(losses).createDocument(command));
        assertThat(store.findDocuments(account)).hasSize(1);
        assertConsistent();

        assertThat(store.createDocument(create(category, "t", "b", "k", LIMITS)))
                .isEqualTo(new Created<>(store.findDocuments(account).getFirst(), true));
        assertThat(store.findDocuments(account)).hasSize(1);
        assertConsistent();

        settlesUnlessTheResendIsLostToo(losses, () -> losing(losses).createCategory(createCategory("새것", "c", LIMITS)));
        assertThat(store.createCategory(createCategory("새것", "c", LIMITS)).replayed()).isTrue();
        assertThat(store.findCategories(account)).hasSize(2);
        assertConsistent();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void lostResponsesOfUpdateAndDeleteTakeEffectOnce(int losses) {
        Document document = document("b");
        // 이미 반영됐는데 버전 충돌이라고 답하면 안 된다. 다시 보내 확인하면 성공이고, 확인하지 못하면 일시 오류다.
        settlesUnlessTheResendIsLostToo(losses, () -> losing(losses)
                .updateDocument(update(document.id(), 1, content("새 본문"), LIMITS)));
        assertThat(store.findDocument(account, document.id()).orElseThrow().content()).isEqualTo("새 본문");
        assertFails(VERSION_CONFLICT, () -> store.updateDocument(update(document.id(), 1, content("새 본문"), LIMITS)));
        assertConsistent();

        settlesUnlessTheResendIsLostToo(losses, () -> {
            losing(losses).deleteDocument(account, document.id(), 2, NOW);
            return null;
        });
        assertFails(DOCUMENT_NOT_FOUND, () -> store.deleteDocument(account, document.id(), 2, NOW));
        assertThat(store.findUsage(account)).isEqualTo(new StorageUsage(0, 0, 1, false));
        // 응답을 잃어 다시 보내도 표시는 정확히 한 개이고 시각은 처음 반영된 삭제의 시각이다.
        assertThat(markers(account)).hasSize(1);
        assertThat(LocalDocumentHubTable.get(DocumentHubItems.deletionMarkerKey(account, document.id())))
                .isEqualTo(DocumentHubItems.deletionMarker(account, document.id(), NOW));
        assertConsistent();
    }

    @Test
    void lostRequestIsResentWithTheSameToken() {
        CategoryId category = category("메모");
        List<String> tokens = new ArrayList<>();
        var flaky = store((operation, request, engine) -> {
            if (request instanceof TransactWriteItemsRequest transaction) {
                tokens.add(transaction.clientRequestToken());
                if (tokens.size() == 1) {
                    throw SdkClientException.create("connection reset");
                }
            }
            return engine.call();
        });
        assertThat(flaky.createDocument(create(category, "t", "b", "k", LIMITS)).replayed()).isFalse();
        assertThat(tokens).hasSize(2);
        assertThat(tokens.get(0)).isEqualTo(tokens.get(1));
        assertConsistent();
    }

    /** 로컬 엔진은 거래 충돌을 드물게만 만들므로 응답을 바꿔 끼운다. */
    @Test
    void conflictsAreRetriedThreeTimesThenTemporary() {
        CategoryId category = category("메모");
        AtomicInteger transactions = new AtomicInteger();
        var contended = store((operation, request, engine) -> {
            if (request instanceof TransactWriteItemsRequest transaction) {
                transactions.incrementAndGet();
                throw TransactionCanceledException.builder().cancellationReasons(transaction.transactItems().stream()
                        .map(item -> CancellationReason.builder().code("TransactionConflict").build()).toList())
                        .build();
            }
            return engine.call();
        });
        assertFails(TEMPORARILY_UNAVAILABLE,
                () -> contended.createDocument(create(category, "t", "b", "k", LIMITS)));
        assertThat(transactions).hasValue(3);
        assertThat(store.findDocuments(account)).isEmpty();
    }

    // ---- 같은 내용의 중복 ----

    @Test
    void sameContentWithDifferentKeysAtOnceCreatesOneDocument() throws Exception {
        for (int round = 0; round < 10; round++) {
            AccountId owner = new AccountId(UUID.randomUUID());
            CategoryId category = store.createCategory(createCategory(owner, "메모", "c", LIMITS)).value().id();
            List<Object> raced = race(20, index -> () ->
                    store.createDocument(createSame(owner, category, "같은 글", "k" + index)));
            assertThat(raced).allMatch(result -> result instanceof Created<?> || result == TEMPORARILY_UNAVAILABLE);
            assertThat(store.findDocuments(owner)).hasSizeLessThanOrEqualTo(1);

            for (int index = 0; index < 20; index++) {
                assertThat(store.createDocument(createSame(owner, category, "같은 글", "k" + index)).value())
                        .isEqualTo(store.findDocuments(owner).getFirst());
            }
            assertThat(store.findDocuments(owner)).hasSize(1);
            assertConsistent(owner);
        }
    }

    /** 묶는 도중 문서가 바뀌면 보낸 글이 사라지지 않게 새 문서를 만든다. */
    @Test
    void editWhileJoiningTheSameContentCreatesANewDocument() {
        CategoryId category = category("메모");
        Document first = store.createDocument(createSame(account, category, "보낸 글", "k1")).value();
        var late = storeAfterChecks(() -> store.updateDocument(update(first.id(), 1, content("고친 글"), LIMITS)));

        var again = late.createDocument(createSame(account, category, "보낸 글", "k2"));
        assertThat(again.replayed()).isFalse();
        assertThat(store.findDocument(account, again.value().id()).orElseThrow().content()).isEqualTo("보낸 글");
        assertThat(store.findDocument(account, first.id()).orElseThrow().content()).isEqualTo("고친 글");
        assertConsistent();
    }

    // ---- 크기, 한도, 짝 ----

    @Test
    void largestDocumentIsStoredAndReplaced() {
        CategoryId category = category("메모");
        String body = "가".repeat(LIMITS.maxContentBytes() / 3) + "a";
        assertThat(body.getBytes(StandardCharsets.UTF_8)).hasSize(LIMITS.maxContentBytes());
        Document document = store.createDocument(create(category, "\uFDFA".repeat(200), body, "k", LIMITS)).value();
        assertThat(store.findDocument(account, document.id())).contains(new DocumentWithContent(document, body));

        String replaced = "나".repeat(LIMITS.maxContentBytes() / 3);
        Document updated = store.updateDocument(update(document.id(), 1, content(replaced), LIMITS));
        assertThat(store.findDocument(account, document.id())).contains(new DocumentWithContent(updated, replaced));
        assertConsistent();
    }

    @Test
    void bodyVersionFollowsOnlyBodyWrites() {
        Document document = document("b");
        store.updateDocument(update(document.id(), 1, title("새 제목"), LIMITS));
        Document moved = store.updateDocument(update(document.id(), 2, move(category("다른 곳")), LIMITS));
        assertThat(store.findDocument(account, document.id())).contains(new DocumentWithContent(moved, "b"));
        assertThat(contentVersion(document.id())).isEqualTo("1");

        Document sameBody = store.updateDocument(update(document.id(), 3, content("b"), LIMITS));
        assertThat(store.findDocument(account, document.id())).contains(new DocumentWithContent(sameBody, "b"));
        assertThat(contentVersion(document.id())).isEqualTo("4");
        assertConsistent();
    }

    @Test
    void ownLimitIsUsedInsteadOfTheDefaultAndIsNeverCopied() {
        CategoryId category = category("메모");
        var usageKey = DocumentHubItems.usageKey(account);
        assertThat(LocalDocumentHubTable.get(usageKey)).doesNotContainKey("limitBytes");

        LocalDocumentHubTable.set(usageKey, "limitBytes", AttributeValue.fromN("20"));
        // 서버 기본값보다 커도, 작아도 개별 한도를 따른다.
        store.createDocument(create(category, "t", "123456789", "k1", limits(5, 200)));
        store.createDocument(create(category, "t", "123456789", "k2", limits(5, 200)));
        assertFails(STORAGE_QUOTA_EXCEEDED, () -> store.createDocument(create(category, "t", "", "k3", LIMITS)));
        assertThat(store.findUsage(account).usedPercent(LIMITS)).isEqualTo(100);
        assertConsistent();
    }

    @Test
    void limitChangedAfterTheCheckIsNotIgnored() {
        CategoryId category = category("메모");
        var late = storeAfterChecks(() -> LocalDocumentHubTable.set(DocumentHubItems.usageKey(account), "limitBytes",
                AttributeValue.fromN("5")));
        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> late.createDocument(create(category, "t", "123456789", "k", LIMITS)));
        assertConsistent();
    }

    // ---- 깨졌거나 규칙이 바뀐 데이터 ----

    @Test
    void documentWithoutBodyCanStillBeDeleted() {
        Document document = document("b");
        LocalDocumentHubTable.remove(DocumentHubItems.bodyKey(account, document.id()));
        assertFails(TEMPORARILY_UNAVAILABLE, () -> store.findDocument(account, document.id()));
        store.deleteDocument(account, document.id(), 1, NOW);
        assertThat(store.findUsage(account)).isEqualTo(new StorageUsage(0, 0, 1, false));
        assertThat(LocalDocumentHubTable.get(DocumentHubItems.deletionMarkerKey(account, document.id())))
                .isEqualTo(DocumentHubItems.deletionMarker(account, document.id(), NOW));
        assertConsistent();
    }

    /**
     * 복구 과정 등으로 같은 번호의 표시가 남아 있고 문서는 살아 있을 때. 삭제는 성공하고 표시 시각은 새 시각으로 바뀐다.
     * 문서가 살아 있는 상태는 이 시험에서만 만든다. 불변식 검사는 삭제 뒤에만 한다.
     */
    @Test
    void staleMarkerDoesNotBlockDeletionAndTakesTheNewTime() {
        Document document = document("b");
        Instant older = NOW.minusSeconds(3600);
        LocalDocumentHubTable.put(DocumentHubItems.deletionMarker(account, document.id(), older));

        store.deleteDocument(account, document.id(), 1, NOW);

        assertThat(LocalDocumentHubTable.get(DocumentHubItems.deletionMarkerKey(account, document.id())))
                .isEqualTo(DocumentHubItems.deletionMarker(account, document.id(), NOW));
        assertThat(markers(account)).hasSize(1);
        assertConsistent();
    }

    @Test
    void nameIsReleasedByItsStoredHash() {
        CategoryId category = category("메모");
        // 정규화 규칙이 바뀌기 전에 저장된 이름을 흉내 낸다.
        String oldHash = "hash-of-older-rule";
        LocalDocumentHubTable.remove(DocumentHubItems.categoryNameKey(account,
                DocumentHubItems.nameHash(DisplayText.categoryName("메모"))));
        LocalDocumentHubTable.put(DocumentHubItems.categoryName(account, oldHash, category));
        LocalDocumentHubTable.set(DocumentHubItems.categoryKey(account, category), "nameHash",
                AttributeValue.fromS(oldHash));

        store.renameCategory(rename(category, 1, "새 이름"));
        assertThat(LocalDocumentHubTable.get(DocumentHubItems.categoryNameKey(account, oldHash))).isEmpty();
        store.deleteCategory(account, category, 2);
        category("새 이름");
        assertConsistent();
    }

    @Test
    void missingReferencesFailWithoutPartialWrites() {
        Document document = document("b");
        LocalDocumentHubTable.set(DocumentHubItems.categoryKey(account, document.categoryId()), "documentCount",
                AttributeValue.fromN("0"));
        CategoryId other = category("다른 곳");
        assertFails(TEMPORARILY_UNAVAILABLE, () -> store.deleteDocument(account, document.id(), 1, NOW));
        assertFails(TEMPORARILY_UNAVAILABLE,
                () -> store.updateDocument(update(document.id(), 1, move(other), LIMITS)));
        assertThat(store.findDocument(account, document.id()).orElseThrow().document()).isEqualTo(document);
        assertThat(store.findUsage(account).documentCount()).isEqualTo(1);

        LocalDocumentHubTable.remove(DocumentHubItems.categoryNameKey(account,
                DocumentHubItems.nameHash(DisplayText.categoryName("다른 곳"))));
        assertFails(TEMPORARILY_UNAVAILABLE, () -> store.deleteCategory(account, other, 1));
        assertFails(TEMPORARILY_UNAVAILABLE, () -> store.renameCategory(rename(other, 1, "새 이름")));
        assertThat(store.findCategories(account)).hasSize(2);
    }

    // ---- 읽기와 쓰기를 동시에 ----

    @Test
    void readersNeverSeeAMixedOrEmptyBody() throws Exception {
        CategoryId category = category("메모");
        Document document = store.createDocument(create(category, "v1", "body-v1", "k", LIMITS)).value();
        AtomicBoolean finished = new AtomicBoolean();
        List<Object> results = race(4, index -> index == 0 ? () -> {
            try {
                for (int version = 1; version < 60; version++) {
                    String next = "v" + (version + 1);
                    store.updateDocument(update(document.id(), version, new DocumentChange(
                            Optional.of(DisplayText.documentTitle(next)), Optional.empty(),
                            Optional.of(MarkdownContent.of("body-" + next, LIMITS))), LIMITS));
                }
                store.deleteDocument(account, document.id(), 60, NOW);
                return 0;
            } finally {
                finished.set(true);
            }
        } : () -> {
            int seen = 0;
            while (!finished.get()) {
                try {
                    var found = store.findDocument(account, document.id());
                    if (found.isEmpty()) {
                        return seen;
                    }
                    assertThat(found.get().content()).isEqualTo("body-" + found.get().document().title().value());
                    seen++;
                } catch (DocumentHubException busy) {
                    assertThat(busy.code()).isEqualTo(TEMPORARILY_UNAVAILABLE);
                }
            }
            return seen;
        });
        assertThat(results.getFirst()).as("쓰기는 모두 성공").isEqualTo(0);
        assertThat(results.subList(1, 4)).allSatisfy(seen -> assertThat((Integer) seen).isPositive());
        assertConsistent();
    }

    // ---- 무작위 순서 ----

    private enum Load { ONE_BY_ONE, TOGETHER }

    /** 끝난 뒤 사용량을 저장소의 읽기가 아니라 실제 항목에서 직접 센다. */
    @ParameterizedTest
    @EnumSource(Load.class)
    void randomOperationsKeepUsageEqualToStoredItems(Load load) throws Exception {
        var limits = new DocumentHubLimits(600, 5, 15, 200);
        int workers = load == Load.ONE_BY_ONE ? 1 : 4;
        AtomicInteger succeeded = new AtomicInteger();
        List<Object> results = race(workers, worker -> () -> {
            Random random = new Random(20_261_223L + worker);
            for (int step = 0; step < 1_000 / workers; step++) {
                try {
                    randomWrite(random, worker + "-" + step, limits);
                    succeeded.incrementAndGet();
                } catch (DocumentHubException refused) {
                    // 거절된 쓰기도 아무것도 바꾸지 않아야 한다.
                }
                if (load == Load.ONE_BY_ONE && step % 50 == 0) {
                    assertConsistent();
                }
            }
            return 0;
        });
        assertThat(results).containsOnly(0);
        assertThat(succeeded.get()).isGreaterThan(200);
        assertThat(store.findUsage(account).usedBytes()).isLessThanOrEqualTo(600);
        assertConsistent();
    }

    private void randomWrite(Random random, String step, DocumentHubLimits limits) {
        List<Category> categories = store.findCategories(account);
        List<Document> documents = store.findDocuments(account);
        Category category = categories.isEmpty()
                ? Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName("없음"), NOW)
                : categories.get(random.nextInt(categories.size()));
        int action = random.nextInt(12);
        if (documents.isEmpty() && action > 6) {
            action = 4;
        }
        Document document = documents.isEmpty() ? null : documents.get(random.nextInt(documents.size()));
        String body = "가".repeat(random.nextInt(30));
        // 셋 중 하나는 앞서 쓴 키를 다시 쓴다.
        String key = random.nextInt(3) == 0 ? "again" + random.nextInt(5) : "k" + step;
        switch (action) {
            case 0, 1 -> store.createCategory(createCategory("c" + random.nextInt(7), key, limits));
            case 2 -> store.renameCategory(rename(category.id(), category.version(), "C" + random.nextInt(7)));
            case 3 -> store.deleteCategory(account, category.id(), category.version());
            case 4, 5 -> store.createDocument(create(category.id(), "t" + random.nextInt(9), body, key, limits));
            case 6 -> store.createDocument(createSame(account, category.id(), "글" + random.nextInt(3), key));
            case 7, 8 -> store.updateDocument(update(document.id(), document.version(), content(body), limits));
            case 9 -> store.updateDocument(update(document.id(), document.version(), move(category.id()), limits));
            case 10 -> store.updateDocument(update(document.id(), document.version(), title("제목" + step), limits));
            default -> store.deleteDocument(account, document.id(), document.version(), NOW);
        }
    }

    // ---- 웹 기본 문서함: 실제 엔진에서 동시 저장 ----

    /** 카테고리 없이 동시에 저장해도 기본 문서함은 하나이고, 모든 문서가 그 안에 저장된다. */
    @Test
    void concurrentWebSavesWithoutCategoryShareOneLibraryOnTheRealEngine() throws Exception {
        var documents = new com.ranikunlabs.platform.documenthub.application.DocumentService(store, UUID::randomUUID,
                java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC), LIMITS);
        var pool = Executors.newFixedThreadPool(10);
        CyclicBarrier start = new CyclicBarrier(10);
        List<Future<Boolean>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            int n = i;
            results.add(pool.submit(() -> {
                start.await();
                documents.create(account, new com.ranikunlabs.platform.documenthub.application.DocumentService.NewDocument(
                        "문서" + n, null, "", com.ranikunlabs.platform.documenthub.domain.DocumentSource.WEB), "dl-" + n);
                return true;
            }));
        }
        for (Future<Boolean> result : results) {
            assertThat(result.get()).isTrue();
        }
        pool.shutdownNow();

        var libraries = store.findCategories(account).stream()
                .filter(category -> category.name().normalized()
                        .equals(com.ranikunlabs.platform.documenthub.domain.DisplayText.categoryName("내 문서").normalized()))
                .toList();
        assertThat(libraries).hasSize(1);
        assertThat(store.findDocuments(account)).hasSize(10)
                .allMatch(document -> document.categoryId().equals(libraries.getFirst().id()));
    }

    // ---- 도우미 ----

    private interface Write {
        void on(DynamoDocumentHubStore store);
    }

    private static DynamoDocumentHubStore store(LocalDocumentHubTable.Around around) {
        return new DynamoDocumentHubStore(LocalDocumentHubTable.around(around), LocalDocumentHubTable.NAME);
    }

    /** 미리 읽기가 끝나고 첫 거래를 보내기 직전에 다른 요청이 끼어든다. */
    private static DynamoDocumentHubStore storeAfterChecks(Runnable change) {
        AtomicBoolean done = new AtomicBoolean();
        return store((operation, request, engine) -> {
            if (operation.equals("transactWriteItems") && done.compareAndSet(false, true)) {
                change.run();
            }
            return engine.call();
        });
    }

    /** 거래를 엔진에 반영한 뒤 응답을 버린다. */
    private static DynamoDocumentHubStore losing(int losses) {
        AtomicInteger remaining = new AtomicInteger(losses);
        return store((operation, request, engine) -> {
            if (!operation.equals("transactWriteItems")) {
                return engine.call();
            }
            try {
                return engine.call();
            } finally {
                if (remaining.getAndDecrement() > 0) {
                    lose();
                }
            }
        });
    }

    private static void lose() {
        throw SdkClientException.create("response lost");
    }

    private static void settlesUnlessTheResendIsLostToo(int losses, Callable<Object> write) {
        try {
            write.call();
            // 두 번 모두 응답을 잃었으면 성공이라고 말할 근거가 없다.
            assertThat(losses).isEqualTo(1);
        } catch (DocumentHubException unknown) {
            assertThat(losses).isEqualTo(2);
            assertThat(unknown.code()).isEqualTo(TEMPORARILY_UNAVAILABLE);
        } catch (Exception unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    private static List<Object> race(int count, IntFunction<Callable<Object>> action) throws Exception {
        CyclicBarrier start = new CyclicBarrier(count);
        try (var executor = Executors.newFixedThreadPool(count)) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                Callable<Object> request = action.apply(index);
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        return request.call();
                    } catch (DocumentHubException failure) {
                        return failure.code();
                    }
                }));
            }
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static void assertFails(DocumentHubErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(DocumentHubException.class,
                failure -> assertThat(failure.code()).isEqualTo(code));
    }

    private void assertConsistent() {
        assertConsistent(account);
    }

    /** 표에 실제로 있는 항목만으로 세고, 짝이 없는 본문이나 이름이 남지 않았는지도 본다. */
    private static void assertConsistent(AccountId owner) {
        Map<String, Map<String, AttributeValue>> items = new HashMap<>();
        LocalDocumentHubTable.items(owner).forEach(item -> items.put(item.get("sk").s(), item));
        long bytes = 0;
        Map<String, Integer> perCategory = new HashMap<>();
        int documents = 0;
        int bodies = 0;
        int categories = 0;
        int names = 0;
        for (var entry : items.entrySet()) {
            String[] key = entry.getKey().split("#", 2);
            var item = entry.getValue();
            switch (key[0]) {
                case "DOC" -> {
                    documents++;
                    var body = items.get("BODY#" + key[1]);
                    long size = utf8(item.get("title").s()) + utf8(body.get("content").s());
                    assertThat(item.get("sizeBytes").n()).isEqualTo(Long.toString(size));
                    assertThat(body.get("version").n()).isEqualTo(item.get("contentVersion").n());
                    assertThat(items).containsKey("CAT#" + item.get("categoryId").s());
                    perCategory.merge(item.get("categoryId").s(), 1, Integer::sum);
                    bytes += size;
                }
                case "BODY" -> bodies++;
                // 지움 표시가 있으면 같은 번호의 문서 정보와 본문은 없어야 한다(같은 거래의 결과).
                case "DEL" -> assertThat(items).doesNotContainKeys("DOC#" + key[1], "BODY#" + key[1]);
                case "CATNAME" -> names++;
                case "CAT" -> {
                    categories++;
                    assertThat(items.get("CATNAME#" + item.get("nameHash").s()).get("categoryId").s())
                            .isEqualTo(key[1]);
                }
                default -> { }
            }
        }
        for (var entry : items.entrySet()) {
            if (entry.getKey().startsWith("CAT#")) {
                assertThat(entry.getValue().get("documentCount").n()).isEqualTo(
                        perCategory.getOrDefault(entry.getKey().substring(4), 0).toString());
            }
        }
        assertThat(bodies).isEqualTo(documents);
        assertThat(names).isEqualTo(categories);
        var usage = items.get("USAGE");
        assertThat(usage.get("usedBytes").n()).isEqualTo(Long.toString(bytes));
        assertThat(usage.get("documentCount").n()).isEqualTo(Integer.toString(documents));
        assertThat(usage.get("categoryCount").n()).isEqualTo(Integer.toString(categories));
    }

    private static long utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private String contentVersion(DocumentId id) {
        return LocalDocumentHubTable.get(DocumentHubItems.documentKey(account, id)).get("contentVersion").n();
    }

    private CategoryId category(String name) {
        return store.createCategory(createCategory(name, "c-" + UUID.randomUUID(), LIMITS)).value().id();
    }

    private Document document(String body) {
        return store.createDocument(create(category("기본"), "t", body, "d-" + UUID.randomUUID(), LIMITS)).value();
    }

    private CreateCategoryCommand createCategory(String name, String key, DocumentHubLimits limits) {
        return createCategory(account, name, key, limits);
    }

    private static CreateCategoryCommand createCategory(AccountId owner, String name, String key,
                                                        DocumentHubLimits limits) {
        return new CreateCategoryCommand(owner,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName(name), NOW),
                new DuplicateGuard("hash-" + key, name, NOW.plus(Duration.ofHours(24))), limits);
    }

    private CreateDocumentCommand create(CategoryId category, String title, String body, String key,
                                         DocumentHubLimits limits) {
        return create(account, category, title, body, key, limits, Optional.empty());
    }

    /** 최근 같은 내용을 중복으로 보는 생성. */
    private static CreateDocumentCommand createSame(AccountId owner, CategoryId category, String body, String key) {
        return create(owner, category, "같은 제목", body, key, limits(600, 15), Optional.of(NOW.plusSeconds(600)));
    }

    private static CreateDocumentCommand create(AccountId owner, CategoryId category, String title, String body,
                                                String key, DocumentHubLimits limits, Optional<Instant> sameUntil) {
        MarkdownContent content = MarkdownContent.of(body, LIMITS);
        return new CreateDocumentCommand(owner, Document.create(new DocumentId(UUID.randomUUID()),
                DisplayText.documentTitle(title), category, content, DocumentSource.MCP, NOW), content,
                new DuplicateGuard("hash-" + key, category.value() + "/" +
                        Integer.toHexString((title + body).hashCode()),
                        NOW.plus(Duration.ofHours(24))), sameUntil, limits);
    }

    private UpdateDocumentCommand update(DocumentId id, int version, DocumentChange change, DocumentHubLimits limits) {
        return new UpdateDocumentCommand(account, id, version, change, limits, NOW.plusSeconds(version));
    }

    private RenameCategoryCommand rename(CategoryId id, int version, String name) {
        return new RenameCategoryCommand(account, id, version, DisplayText.categoryName(name), NOW.plusSeconds(1));
    }

    private static DocumentChange title(String title) {
        return new DocumentChange(Optional.of(DisplayText.documentTitle(title)), Optional.empty(), Optional.empty());
    }

    private static DocumentChange content(String body) {
        return new DocumentChange(Optional.empty(), Optional.empty(), Optional.of(MarkdownContent.of(body, LIMITS)));
    }

    private static DocumentChange move(CategoryId category) {
        return new DocumentChange(Optional.empty(), Optional.of(category), Optional.empty());
    }

    private static DocumentHubLimits limits(long bytes, int documents) {
        return new DocumentHubLimits(bytes, LIMITS.maxCategories(), documents, LIMITS.maxContentBytes());
    }
}
