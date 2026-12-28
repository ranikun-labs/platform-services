package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.DocumentService.DocumentEdit;
import com.ranikunlabs.platform.documenthub.application.DocumentService.NewDocument;
import com.ranikunlabs.platform.documenthub.application.SearchService.Page;
import com.ranikunlabs.platform.documenthub.application.SearchService.Query;
import com.ranikunlabs.platform.documenthub.application.UsageService.UsageSummary;
import com.ranikunlabs.platform.documenthub.application.port.IdGenerator;
import com.ranikunlabs.platform.documenthub.application.port.InMemoryDocumentHubStore;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.UsageState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_NOT_FOUND;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_TOO_LARGE;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.INVALID_CURSOR;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.INVALID_REQUEST;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.VERSION_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class DocumentHubServicesTest {

    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final InMemoryDocumentHubStore store = new InMemoryDocumentHubStore();
    private final TestClock clock = new TestClock();
    private final CategoryService categories = new CategoryService(store, UUID::randomUUID, clock, LIMITS);
    private final DocumentService documents = documents(UUID::randomUUID);
    private final SearchService search = new SearchService(store);
    private final UsageService usage = new UsageService(store, LIMITS);

    // ---- 지움 표시(계약 §10.1)

    @Test
    void deletingLeavesOneMarkerWithTheServerTimeAndTheRepeatKeepsIt() {
        CategoryId category = category("메모");
        Document document = document(category, "지울 글");
        clock.advance(Duration.ofSeconds(5));
        Instant deletedAt = clock.instant();

        documents.delete(account, document.id(), 1);

        assertThat(store.deletionMarker(account, document.id())).contains(deletedAt);
        clock.advance(Duration.ofMinutes(3));
        // 다시 지우면 없는 문서로 답하고, 표시의 시각은 처음 값 그대로다.
        assertFails(DOCUMENT_NOT_FOUND, () -> documents.delete(account, document.id(), 1));
        assertThat(store.deletionMarker(account, document.id())).contains(deletedAt);
    }

    /** 남아 있던 표시가 있어도 삭제는 성공하고, 표시 시각은 이번 삭제의 시각으로 바뀐다. */
    @Test
    void aStaleMarkerDoesNotBlockDeletionAndTakesTheNewTime() {
        CategoryId category = category("메모");
        Document document = document(category, "남은 표시가 있는 글");
        store.seedDeletionMarker(account, document.id(), clock.instant().minusSeconds(3600));
        clock.advance(Duration.ofSeconds(7));
        Instant deletedAt = clock.instant();

        documents.delete(account, document.id(), 1);

        assertThat(store.deletionMarker(account, document.id())).contains(deletedAt);
        assertFails(DOCUMENT_NOT_FOUND, () -> documents.get(account, document.id()));
    }

    @Test
    void deletingAnotherAccountsDocumentLeavesNoMarker() {
        CategoryId category = category("메모");
        Document document = document(category, "남의 글");
        AccountId stranger = new AccountId(UUID.randomUUID());

        assertFails(DOCUMENT_NOT_FOUND, () -> documents.delete(stranger, document.id(), 1));
        assertThat(store.deletionMarker(stranger, document.id())).isEmpty();
        assertThat(store.deletionMarker(account, document.id())).isEmpty();
    }

    @Test
    void aFailedVersionCheckLeavesNoMarker() {
        CategoryId category = category("메모");
        Document document = document(category, "버전이 다른 글");

        assertFails(VERSION_CONFLICT, () -> documents.delete(account, document.id(), 2));
        assertThat(store.deletionMarker(account, document.id())).isEmpty();
        assertThat(documents.get(account, document.id()).document().id()).isEqualTo(document.id());
    }

    @Test
    void theMarkerIsInvisibleToUsageAndCategoryCounts() {
        CategoryId category = category("메모");
        Document document = document(category, "사라질 글");
        documents.delete(account, document.id(), 1);

        assertThat(usage.get(account)).isEqualTo(new UsageSummary(0, UsageState.EMPTY, 0, 1));
        assertThat(categories.list(account)).singleElement().satisfies(found -> assertThat(found.documentCount())
                .isZero());
        assertThat(search.search(account, new Query(category, "사라질", null, null)).items()).isEmpty();
        assertFails(DOCUMENT_NOT_FOUND, () -> documents.get(account, document.id()));
    }

    // ---- 검색

    @Test
    void searchFindsKoreanDecomposedFullWidthAndCaseVariants() {
        CategoryId category = category("메모");
        Document korean = document(category, Normalizer.normalize("주간 회의록 정리", Normalizer.Form.NFD));
        Document latin = document(category, "ＰＲＯＪＥＣＴ   Plan");
        document(category, "관계없는 글");

        assertThat(find("회의")).containsExactly(korean);
        assertThat(find(Normalizer.normalize("회의록", Normalizer.Form.NFD))).containsExactly(korean);
        assertThat(find("  project plan ")).containsExactly(latin);
        assertThat(find("없는 말")).isEmpty();
        assertThat(find("ㅎㅇㄹ")).isEmpty();
        assertThat(find("정리 회의록")).isEmpty();
        // 특수 문자는 글자 그대로 찾는다.
        assertThat(find(".*")).isEmpty();
        assertThat(find("%")).isEmpty();
    }

    @Test
    void searchDoesNotLookIntoContent() {
        create(new NewDocument("제목", category("메모"), "본문에만 있는 비밀단어", DocumentSource.WEB), "k");
        assertThat(find("비밀단어")).isEmpty();
    }

    @Test
    void categoryFilterReturnsOnlyThatCategoryAndNothingForUnknownOnes() {
        CategoryId first = category("하나");
        CategoryId second = category("둘");
        Document document = document(first, "같은 제목");
        document(second, "같은 제목");

        assertThat(search.search(account, new Query(first, "같은", null, null)).items()).containsExactly(document);
        assertThat(search.search(account, new Query(new CategoryId(UUID.randomUUID()), null, null, null)).items())
                .isEmpty();
    }

    @Test
    void pagesCoverEveryDocumentOnceInRecentOrder() {
        CategoryId category = category("메모");
        for (int i = 0; i < 45; i++) {
            document(category, "문서 " + i);
            // 같은 시각이 여러 건 생기게 한다.
            if (i % 4 == 0) {
                clock.advance(Duration.ofMillis(1));
            }
        }
        for (int limit : new int[] {1, 7, 15, 44, 45, 46, 50}) {
            List<Document> all = new ArrayList<>();
            List<Integer> sizes = new ArrayList<>();
            String cursor = null;
            do {
                Page page = search.search(account, new Query(null, null, Math.min(limit, 50), cursor));
                all.addAll(page.items());
                sizes.add(page.items().size());
                cursor = page.nextCursor().orElse(null);
            } while (cursor != null);

            assertThat(all).hasSize(45).doesNotHaveDuplicates().isSortedAccordingTo(Document.RECENTLY_UPDATED_FIRST);
            assertThat(sizes).as("빈 마지막 페이지가 없다").doesNotContain(0).hasSize((45 + limit - 1) / limit);
        }
        assertThat(search.search(account, new Query(null, null, null, null)).items()).hasSize(20);
    }

    @Test
    void equalTimesAreOrderedByIdTextDescending() {
        // UUID.compareTo로는 8…이 7…보다 작다고 나온다.
        Iterator<UUID> ids = List.of(UUID.fromString("80000000-0000-4000-8000-000000000000"),
                UUID.fromString("70000000-0000-4000-8000-000000000000")).iterator();
        CategoryId category = category("메모");
        DocumentService fixed = documents(ids::next);
        Document high = fixed.create(account, web(category, "a"), "k1").value();
        Document low = fixed.create(account, web(category, "b"), "k2").value();

        Page first = search.search(account, new Query(null, null, 1, null));
        assertThat(first.items()).containsExactly(high);
        assertThat(search.search(account, new Query(null, null, 1, first.nextCursor().orElseThrow())).items())
                .containsExactly(low);
    }

    @Test
    void updatedDocumentMovesToTheFront() {
        CategoryId category = category("메모");
        Document old = document(category, "오래된 글");
        clock.advance(Duration.ofSeconds(1));
        Document recent = document(category, "새 글");
        clock.advance(Duration.ofSeconds(1));
        Document edited = documents.update(account, old.id(), new DocumentEdit(null, null, "고침"), 1);
        assertThat(find(null)).containsExactly(edited, recent);
    }

    @Test
    void cursorIsBoundToTheSearchAndRejectsTampering() {
        CategoryId category = category("메모");
        document(category, "가 1");
        document(category, "가 2");
        String cursor = search.search(account, new Query(null, "가", 1, null)).nextCursor().orElseThrow();
        String json = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);

        assertThat(json).doesNotContain(account.value().toString());
        assertThat(cursor).hasSizeLessThanOrEqualTo(512);
        assertThat(search.search(account, new Query(null, " 가 ", 1, cursor)).items()).hasSize(1);
        assertFails(INVALID_CURSOR, () -> search.search(account, new Query(null, "나", 1, cursor)));
        assertFails(INVALID_CURSOR, () -> search.search(account, new Query(category, "가", 1, cursor)));
        assertFails(INVALID_CURSOR, () -> search.search(account, new Query(null, null, 1, cursor)));
        for (String broken : List.of("", "%%%", "가", cursor + "=", "a".repeat(513), encode("{}"),
                encode(json + " "), encode(json.replace("\"version\":1", "\"version\":2")),
                encode(json.replaceFirst("\\d{4}-", "2026-13-")), encode(json.replaceFirst("T\\d\\d", "T99")))) {
            assertFails(INVALID_CURSOR, () -> search.search(account, new Query(null, "가", 1, broken)));
        }
    }

    @Test
    void searchInputLimits() {
        assertInvalid("limit", () -> search.search(account, new Query(null, null, 0, null)));
        assertInvalid("limit", () -> search.search(account, new Query(null, null, 51, null)));
        assertInvalid("query", () -> search.search(account, new Query(null, "  ", null, null)));
        assertInvalid("query", () -> search.search(account, new Query(null, "가".repeat(101), null, null)));
        assertThat(find("가".repeat(100))).isEmpty();
    }

    // ---- 생성과 수정

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "-a", "a b", "한글", "a\n"})
    void malformedIdempotencyKeysAreRejected(String key) {
        CategoryId category = category("메모");
        assertInvalid("idempotencyKey", () -> documents.create(account, web(category, "a"), key));
        assertInvalid("idempotencyKey", () -> categories.create(account, "이름", key));
    }

    @Test
    void idempotencyKeyLengthLimit() {
        category("메모");
        categories.create(account, "이름", "a".repeat(128));
        assertInvalid("idempotencyKey", () -> categories.create(account, "이름 2", "a".repeat(129)));
    }

    @Test
    void sameKeyIsRememberedForOneDay() {
        CategoryId category = category("메모");
        Document first = create(web(category, "a"), "k");
        clock.advance(Duration.ofHours(24).minusMillis(1));
        assertThat(documents.create(account, web(category, " a "), "k").value()).isEqualTo(first);
        assertFails(DocumentHubErrorCode.IDEMPOTENCY_KEY_REUSED,
                () -> documents.create(account, web(category, "b"), "k"));
        clock.advance(Duration.ofMillis(1));
        assertThat(documents.create(account, web(category, "a"), "k").replayed()).isFalse();
    }

    @Test
    void onlyMcpDeduplicatesSameContentAcrossKeys() {
        CategoryId category = category("메모");
        var fromAi = new NewDocument("a", category, "b", DocumentSource.MCP);
        Document first = create(fromAi, "k1");
        clock.advance(Duration.ofMinutes(10).minusMillis(1));
        assertThat(documents.create(account, fromAi, "k2").value()).isEqualTo(first);
        assertThat(documents.create(account, web(category, "a"), "k3").replayed()).isFalse();
        clock.advance(Duration.ofMillis(1));
        assertThat(documents.create(account, fromAi, "k4").replayed()).isFalse();
    }

    @Test
    void clashingIdIsRetriedOnceWithANewId() {
        CategoryId category = category("메모");
        UUID used = document(category, "a").id().value();
        UUID fresh = UUID.randomUUID();
        Iterator<UUID> recovering = List.of(used, fresh).iterator();
        assertThat(documents(recovering::next).create(account, web(category, "b"), "k1").value().id().value())
                .isEqualTo(fresh);
        assertFails(TEMPORARILY_UNAVAILABLE, () -> documents(() -> used).create(account, web(category, "c"), "k2"));
    }

    @Test
    void invalidRequestsNameTheField() {
        CategoryId category = category("메모");
        Document document = document(category, "a");
        assertInvalid("title", () -> create(new NewDocument(null, category, "", DocumentSource.WEB), "k"));
        // 웹은 카테고리를 생략하면 기본 문서함에 저장한다(계약 §3.1). MCP는 생략을 여전히 거부한다.
        assertInvalid("categoryId", () -> create(new NewDocument("a", null, "", DocumentSource.MCP), "k"));
        assertInvalid("content", () -> create(new NewDocument("a", category, null, DocumentSource.WEB), "k"));
        assertInvalid("change", () -> documents.update(account, document.id(), new DocumentEdit(null, null, null), 1));
        assertInvalid("expectedVersion", () -> documents.delete(account, document.id(), 0));
        assertInvalid("expectedVersion", () -> categories.delete(account, category, 0));
        assertFails(DOCUMENT_TOO_LARGE, () -> documents.update(account, document.id(),
                new DocumentEdit(null, null, "a".repeat(102_401)), 1));
        assertFails(DOCUMENT_NOT_FOUND, () -> documents.get(account, new DocumentId(UUID.randomUUID())));
    }

    @Test
    void anotherAccountGetsTheSameAnswerAsForAMissingDocument() {
        CategoryId category = category("메모");
        Document document = document(category, "a");
        AccountId stranger = new AccountId(UUID.randomUUID());

        for (DocumentId id : List.of(document.id(), new DocumentId(UUID.randomUUID()))) {
            assertFails(DOCUMENT_NOT_FOUND, () -> documents.get(stranger, id));
            assertFails(DOCUMENT_NOT_FOUND, () -> documents.delete(stranger, id, 1));
            assertFails(DOCUMENT_NOT_FOUND,
                    () -> documents.update(stranger, id, new DocumentEdit("b", null, null), 1));
        }
        assertThat(search.search(stranger, new Query(category, "a", null, null)).items()).isEmpty();
        assertThat(categories.list(stranger)).isEmpty();
        assertThat(usage.get(stranger)).isEqualTo(new UsageSummary(0, UsageState.EMPTY, 0, 0));
        assertThat(documents.get(account, document.id()).document()).isEqualTo(document);
    }

    @Test
    void missingAccountIsAProgrammingErrorNotAnAnonymousRead() {
        assertThatNullPointerException().isThrownBy(() -> categories.list(null));
        assertThatNullPointerException().isThrownBy(() -> documents.get(null, new DocumentId(UUID.randomUUID())));
        assertThatNullPointerException().isThrownBy(
                () -> search.search(null, new Query(null, null, null, null)));
        assertThatNullPointerException().isThrownBy(() -> usage.get(null));
    }

    @Test
    void categoriesAreListedByNameAndUsageIsSummarised() {
        category("나");
        category("가");
        Category renamed = categories.rename(account, category("다"), "0번", 1);
        document(renamed.id(), "a");
        assertThat(categories.list(account)).extracting(category -> category.name().value())
                .containsExactly("0번", "가", "나");
        assertThat(usage.get(account)).isEqualTo(new UsageSummary(0, UsageState.NORMAL, 1, 3));
    }

    /** 값 객체가 실수로 로그에 찍혀도 사용자 글이 나오지 않는다. */
    @Test
    void textRepresentationsHideUserInput() {
        String marker = "표식문자열";
        CategoryId category = category(marker);
        var request = new NewDocument(marker, category, marker, DocumentSource.WEB);
        Document document = create(request, "k");
        var query = new Query(null, marker, null, null);
        assertThat(List.of(request, document, documents.get(account, document.id()), categories.list(account), query,
                search.search(account, query), new DocumentEdit(marker, null, marker), document.title()).toString())
                .doesNotContain(marker);
    }

    // ---- 도우미

    private DocumentService documents(IdGenerator ids) {
        return new DocumentService(store, ids, clock, LIMITS);
    }

    private CategoryId category(String name) {
        return categories.create(account, name, "c-" + UUID.randomUUID()).value().id();
    }

    private Document document(CategoryId category, String title) {
        return create(web(category, title), "d-" + UUID.randomUUID());
    }

    private Document create(NewDocument request, String key) {
        return documents.create(account, request, key).value();
    }

    private List<Document> find(String text) {
        return search.search(account, new Query(null, text, null, null)).items();
    }

    private static NewDocument web(CategoryId category, String title) {
        return new NewDocument(title, category, "b", DocumentSource.WEB);
    }

    private static String encode(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String field, Runnable action) {
        assertThat(assertFails(INVALID_REQUEST, action).field()).isEqualTo(Optional.of(field));
    }

    private static DocumentHubException assertFails(DocumentHubErrorCode code, Runnable action) {
        var failure = catchThrowableOfType(DocumentHubException.class, action::run);
        assertThat(failure).as("expected %s", code).isNotNull();
        assertThat(failure.code()).isEqualTo(code);
        return failure;
    }

    private static final class TestClock extends Clock {

        private Instant now = Instant.parse("2026-01-02T03:04:05.678Z");

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
