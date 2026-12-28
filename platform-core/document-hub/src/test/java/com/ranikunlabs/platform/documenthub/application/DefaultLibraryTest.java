package com.ranikunlabs.platform.documenthub.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.application.DocumentService.DocumentEdit;
import com.ranikunlabs.platform.documenthub.application.DocumentService.NewDocument;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.InMemoryDocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.PausedWritesStore;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** 웹 기본 문서함(계약 §3.1, §4.4, §4.7). 카테고리를 생략한 웹 생성만 다룬다. */
class DefaultLibraryTest {

    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;
    private static final String NAME = DocumentService.DEFAULT_LIBRARY_NAME;

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final Document[] racedFirst = new Document[1];
    private final InMemoryDocumentHubStore store = new InMemoryDocumentHubStore();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-28T03:00:00Z"), ZoneOffset.UTC);

    @Test
    void theFirstOmittedSaveCreatesTheLibraryAndTheNextOneReusesIt() {
        var documents = documents(store);
        Document first = documents.create(account, web("첫 글"), "k1").value();
        Document second = documents.create(account, web("둘째 글"), "k2").value();

        assertThat(first.categoryId()).isEqualTo(second.categoryId());
        assertThat(libraries()).hasSize(1);
        assertThat(store.findCategories(account)).hasSize(1);
    }

    /** 동시 요청 스물다섯 건에도 기본 문서함은 하나다. */
    @Test
    void concurrentOmittedSavesShareOneLibrary() throws Exception {
        var documents = documents(store);
        List<Future<Document>> results = runConcurrently(25, i -> documents.create(account, web("문서" + i), "race-" + i)
                .value());
        for (Future<Document> result : results) {
            result.get();
        }
        assertThat(libraries()).hasSize(1);
        assertThat(store.findDocuments(account)).hasSize(25);
    }

    /** 카테고리 29개에서 두 요청이 겹치면 한쪽은 만들고 다른 쪽은 이미 생긴 문서함을 쓴다. 30개를 넘지 않는다. */
    @Test
    void overlapAtTwentyNineCategoriesEndsWithOneLibraryAndThirtyCategories() throws Exception {
        seedCategories(29);
        var documents = documents(store);
        List<Future<Document>> results = runConcurrently(2, i -> documents.create(account, web("문서" + i), "ov-" + i)
                .value());
        for (Future<Document> result : results) {
            result.get();
        }
        assertThat(libraries()).hasSize(1);
        assertThat(store.findCategories(account)).hasSize(30);
    }

    @Test
    void thirtyCategoriesWithoutTheLibraryIsALimitErrorAndCreatesNothing() {
        seedCategories(30);
        var documents = documents(store);

        assertFailure(DocumentHubErrorCode.CATEGORY_LIMIT_REACHED, () -> documents.create(account, web("a"), "k1"));
        assertThat(store.findDocuments(account)).isEmpty();
        assertThat(store.findCategories(account)).hasSize(30);
    }

    @Test
    void thirtyCategoriesWithTheLibraryReusesIt() {
        seedCategories(29);
        store.createDefaultCategory(account, Category.create(new CategoryId(UUID.randomUUID()),
                com.ranikunlabs.platform.documenthub.domain.DisplayText.categoryName(NAME), clock.instant()), LIMITS);

        assertThat(documents(store).create(account, web("a"), "k1").value().categoryId()).isNotNull();
        assertThat(store.findCategories(account)).hasSize(30);
    }

    /** 문서 수가 찬 계정에서는 기본 문서함도 만들지 않는다. */
    @Test
    void aFullDocumentCountCreatesNoEmptyLibrary() {
        var limits = new DocumentHubLimits(10_485_760L, 30, 1, 102_400);
        var documents = documents(store, limits);
        documents.create(account, web("첫"), "k1");
        long before = store.findCategories(account).size();

        assertFailure(DocumentHubErrorCode.DOCUMENT_LIMIT_REACHED, () -> documents.create(account, web("둘"), "k2"));
        assertThat(store.findCategories(account)).hasSize((int) before);
    }

    /** 용량이 찬 계정에서도 빈 문서함이 생기지 않는다. */
    @Test
    void aFullStorageCreatesNoEmptyLibrary() {
        var limits = new DocumentHubLimits(10, 30, 200, 102_400);
        var documents = documents(store, limits);
        assertFailure(DocumentHubErrorCode.STORAGE_QUOTA_EXCEEDED,
                () -> documents.create(account, web("열한글자를넘는제목입니다"), "k1"));
        assertThat(store.findCategories(account)).isEmpty();
    }

    @Test
    void aRenamedLibraryIsNotReusedByThePlainNameButTheSameKeyStillReturnsTheEarlierDocument() {
        var documents = documents(store);
        Document first = documents.create(account, web("처음"), "k1").value();
        CategoryId library = first.categoryId();
        var categories = new CategoryService(store, UUID::randomUUID, clock, LIMITS);
        var renamed = categories.rename(account, library, "바뀐문서함", 1);
        assertThat(renamed.name().value()).isEqualTo("바뀐문서함");

        var replay = documents.create(account, web("처음"), "k1");
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.value().id()).isEqualTo(first.id());
        assertThat(store.findCategories(account)).hasSize(1);
    }

    @Test
    void aSameKeyReplayAfterTheLibraryWasDeletedStillReturnsTheEarlierDocumentOrNotFound() {
        var documents = documents(store);
        Document first = documents.create(account, web("처음"), "k1").value();
        var categories = new CategoryService(store, UUID::randomUUID, clock, LIMITS);
        categories.rename(account, first.categoryId(), "다른이름", 1);
        // 문서가 있으므로 카테고리는 지울 수 없다. 재전송은 여전히 앞선 문서를 돌려준다.
        assertThat(documents.create(account, web("처음"), "k1").value().id()).isEqualTo(first.id());
    }

    /** 생략한 요청과 번호를 적은 요청은 같은 키라도 다른 내용이다. */
    @Test
    void omittedAndNumberedRequestsWithTheSameKeyAreDifferent() {
        var documents = documents(store);
        Document omitted = documents.create(account, web("같은글"), "k1").value();
        CategoryId other = new CategoryService(store, UUID::randomUUID, clock, LIMITS)
                .create(account, "직접", "c1").value().id();

        assertFailure(DocumentHubErrorCode.IDEMPOTENCY_KEY_REUSED, () -> documents.create(account,
                new NewDocument("같은글", other, "", DocumentSource.WEB), "k1"));
        assertThat(omitted.categoryId()).isNotEqualTo(other);
    }

    /** 저장 직전에 기본 문서함이 지워지면 한 번 더 찾거나 만들어 저장한다. 카테고리 오류를 이용자에게 주지 않는다. */
    @Test
    void aLibraryDeletedJustBeforeTheSaveIsRecreatedOnce() {
        store.createDefaultCategory(account, Category.create(new CategoryId(UUID.randomUUID()),
                com.ranikunlabs.platform.documenthub.domain.DisplayText.categoryName(NAME), clock.instant()), LIMITS);
        CategoryId stale = libraries().get(0).id();
        boolean[] deletedOnce = {false};
        DocumentHubStore interfering = (DocumentHubStore) Proxy.newProxyInstance(
                DocumentHubStore.class.getClassLoader(), new Class<?>[]{DocumentHubStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("createDocument") && !deletedOnce[0]) {
                        deletedOnce[0] = true;
                        store.deleteCategory(account, stale, 1);
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });

        Document saved = documents(interfering).create(account, web("지워진 뒤"), "k1").value();
        assertThat(deletedOnce[0]).isTrue();
        assertThat(saved.categoryId()).isNotEqualTo(stale);
        assertThat(libraries()).hasSize(1);
    }

    /**
     * 같은 키의 두 요청이 겹쳤다. 뒤의 요청이 앞선 결과를 읽기 전에 앞선 요청이 저장을 끝냈고, 뒤의 요청은 이제 가득 찬 계정을 본다.
     * 업무 거절이 아니라 이미 저장된 결과를 돌려줘야 한다.
     */
    @Test
    void aSameKeyRequestRacingTheFirstSaveGetsTheSavedDocumentNotALimitError() {
        var limits = new DocumentHubLimits(10_485_760L, 30, 1, 102_400);
        var raced = new boolean[] {false};
        DocumentHubStore racing = (DocumentHubStore) Proxy.newProxyInstance(
                DocumentHubStore.class.getClassLoader(), new Class<?>[]{DocumentHubStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("replayDocument") && !raced[0]) {
                        raced[0] = true;
                        // 뒤 요청의 앞선 결과 확인 직후, 앞선 요청이 같은 키로 저장을 끝낸다.
                        Document first = documents(store, limits).create(account, web("같은 글"), "k1").value();
                        racedFirst[0] = first;
                        return java.util.Optional.empty();
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });

        var result = documents(racing, limits).create(account, web("같은 글"), "k1");

        assertThat(result.replayed()).isTrue();
        assertThat(result.value().id()).isEqualTo(racedFirst[0].id());
        assertThat(store.findDocuments(account)).hasSize(1);
    }

    /** 카테고리를 준 같은 키의 경쟁도 같은 결과를 돌려준다. 저장소가 확인과 거절을 한 거래 안에서 다시 본다. */
    @Test
    void anExplicitCategoryRequestRacingTheFirstSaveGetsTheSavedDocument() {
        var limits = new DocumentHubLimits(10_485_760L, 30, 1, 102_400);
        CategoryId category = new CategoryService(store, UUID::randomUUID, clock, LIMITS)
                .create(account, "직접", "c1").value().id();
        var raced = new boolean[] {false};
        DocumentHubStore racing = (DocumentHubStore) Proxy.newProxyInstance(
                DocumentHubStore.class.getClassLoader(), new Class<?>[]{DocumentHubStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("createDocument") && !raced[0]) {
                        // 저장 직전에 같은 키의 앞선 요청이 끝난다. 저장소의 거래는 앞선 결과를 먼저 본다.
                        raced[0] = true;
                        racedFirst[0] = documents(store, limits).create(account,
                                new NewDocument("같은 글", category, "", DocumentSource.WEB), "k2").value();
                    }
                    try {
                        return method.invoke(store, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });

        var result = documents(racing, limits).create(account,
                new NewDocument("같은 글", category, "", DocumentSource.WEB), "k2");

        assertThat(result.replayed()).isTrue();
        assertThat(result.value().id()).isEqualTo(racedFirst[0].id());
    }

    /** 기본 문서함은 계정마다 따로 생긴다. */
    @Test
    void librariesAreSeparatedPerAccount() {
        var other = new AccountId(UUID.randomUUID());
        var documents = documents(store);
        Document mine = documents.create(account, web("나"), "k1").value();
        Document theirs = documents.create(other, web("남"), "k1").value();

        assertThat(mine.categoryId()).isNotEqualTo(theirs.categoryId());
        assertThat(store.findCategories(account)).hasSize(1);
        assertThat(store.findCategories(other)).hasSize(1);
    }

    @Test
    void aClosedAccountCreatesNothingAndCountsNothing() {
        store.close(account);
        assertFailure(DocumentHubErrorCode.DOCUMENT_HUB_CLOSED, () -> documents(store).create(account, web("a"), "k1"));
        assertThat(store.findCategories(account)).isEmpty();
    }

    @Test
    void updateWithoutACategoryKeepsTheDocumentWhere() {
        var documents = documents(store);
        Document saved = documents.create(account, web("a"), "k1").value();
        Document updated = documents.update(account, saved.id(), new DocumentEdit("b", null, null), saved.version());
        assertThat(updated.categoryId()).isEqualTo(saved.categoryId());
    }

    /** AI 진입은 카테고리를 생략하면 여전히 거부된다. MCP도 같은 규칙이다. */
    @Test
    void aMcpCreateWithoutACategoryIsInvalidAndNamesTheField() {
        var documents = documents(store);
        assertThatThrownBy(() -> documents.create(account,
                        new NewDocument("a", null, "", DocumentSource.MCP), "k1"))
                .isInstanceOfSatisfying(DocumentHubException.class, refused -> {
                    assertThat(refused.code()).isEqualTo(DocumentHubErrorCode.INVALID_REQUEST);
                    assertThat(refused.field()).contains("categoryId");
                });
        assertThat(store.findCategories(account)).isEmpty();
    }

    /** 쓰기 중단 중에는 생략 요청도 번호 요청과 같이 WRITES_PAUSED이고, 같은 키 재전송도 마찬가지다. */
    @Test
    void omittedCreatesAreRefusedWhileWritesArePausedEvenOnReplay() {
        documents(store).create(account, web("앞선"), "k1");
        var paused = new PausedWritesStore(store);
        var documents = documents(paused);

        assertFailure(DocumentHubErrorCode.WRITES_PAUSED, () -> documents.create(account, web("앞선"), "k1"));
        assertFailure(DocumentHubErrorCode.WRITES_PAUSED, () -> documents.create(account, web("새"), "k2"));
        assertThat(store.findDocuments(account)).hasSize(1);
    }

    private DocumentService documents(DocumentHubStore target) {
        return documents(target, LIMITS);
    }

    private DocumentService documents(DocumentHubStore target, DocumentHubLimits limits) {
        return new DocumentService(target, UUID::randomUUID, clock, limits);
    }

    private List<Category> libraries() {
        return store.findCategories(account).stream()
                .filter(category -> category.name().normalized()
                        .equals(com.ranikunlabs.platform.documenthub.domain.DisplayText.categoryName(NAME).normalized()))
                .toList();
    }

    private void seedCategories(int count) {
        var categories = new CategoryService(store, UUID::randomUUID, clock, LIMITS);
        for (int i = 0; i < count; i++) {
            categories.create(account, "분류" + i, "seed-" + i);
        }
    }

    private static NewDocument web(String title) {
        return new NewDocument(title, null, "", DocumentSource.WEB);
    }

    private interface Action {
        Document run(int index) throws Exception;
    }

    private static List<Future<Document>> runConcurrently(int count, Action action) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Document>> results = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int index = i;
            results.add(pool.submit(() -> {
                start.await();
                return action.run(index);
            }));
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS);
        return results;
    }

    private static void assertFailure(DocumentHubErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(DocumentHubException.class,
                refused -> assertThat(refused.code()).isEqualTo(code));
    }
}
