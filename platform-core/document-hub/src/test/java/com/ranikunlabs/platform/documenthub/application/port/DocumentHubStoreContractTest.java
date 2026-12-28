package com.ranikunlabs.platform.documenthub.application.port;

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
import com.ranikunlabs.platform.documenthub.domain.MarkdownContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_NAME_CONFLICT;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_NOT_EMPTY;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_NOT_FOUND;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_HUB_CLOSED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_NOT_FOUND;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.IDEMPOTENCY_KEY_REUSED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.STORAGE_QUOTA_EXCEEDED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.VERSION_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * 모든 {@link DocumentHubStore} 구현이 통과해야 하는 시험. 구현마다 상속해서 저장소와 계정 닫기만 채운다.
 * 시험마다 새 계정을 쓰므로 저장소를 비우지 않아도 된다.
 */
public abstract class DocumentHubStoreContractTest {

    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05.678Z");
    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;

    private final AccountId account = new AccountId(UUID.randomUUID());

    protected abstract DocumentHubStore store();

    /** 계정 삭제 절차처럼 사용량 상태를 닫힘으로 바꾼다. 저장한 적이 없는 계정도 닫을 수 있어야 한다. */
    protected abstract void close(AccountId accountId);

    /**
     * 같은 계정의 쓰기가 몰릴 때 일부를 {@code TEMPORARILY_UNAVAILABLE}로 거부할 수 있는 저장소만 {@code true}로 바꾼다.
     * 거부를 허용해도 한도, 중복, 사용량 확인은 똑같이 하고, 거부된 요청을 다시 보낸 최종 결과까지 확인한다.
     */
    protected boolean mayRejectUnderContention() {
        return false;
    }

    // ---- 기본 저장과 읽기

    @Test
    void untouchedAccountIsEmpty() {
        assertThat(store().findUsage(account)).isEqualTo(StorageUsage.EMPTY);
        assertThat(store().findCategories(account)).isEmpty();
        assertThat(store().findDocuments(account)).isEmpty();
        assertThat(store().findDocument(account, new DocumentId(UUID.randomUUID()))).isEmpty();
    }

    @Test
    void createdDocumentIsReadBackExactly() {
        Category category = category("메모");
        String body = "# 제목\r\n본문 😀\n";
        Created<Document> created = store().createDocument(create(category.id(), "첫 문서", body, "k1", LIMITS));

        assertThat(created.replayed()).isFalse();
        var found = store().findDocument(account, created.value().id()).orElseThrow();
        assertThat(found.document()).isEqualTo(created.value());
        assertThat(found.content()).isEqualTo(body);
        assertThat(store().findDocuments(account)).containsExactly(created.value());
        assertThat(onlyCategory().documentCount()).isEqualTo(1);
        assertThat(onlyCategory().version()).isEqualTo(1);
        assertConsistent();
    }

    @Test
    void updateMovesAndResizesInOneStep() {
        Category from = category("처음");
        Category to = category("다음");
        Document document = document(from.id(), "제목", "aaaa");

        Document updated = store().updateDocument(new UpdateDocumentCommand(account, document.id(), 1,
                new DocumentChange(Optional.of(DisplayText.documentTitle("새 제목")), Optional.of(to.id()),
                        Optional.of(content("bb"))), LIMITS, NOW.plusSeconds(1)));

        assertThat(updated.version()).isEqualTo(2);
        assertThat(updated.createdAt()).isEqualTo(NOW);
        assertThat(updated.updatedAt()).isEqualTo(NOW.plusSeconds(1));
        var found = store().findDocument(account, document.id()).orElseThrow();
        assertThat(found.document()).isEqualTo(updated);
        assertThat(found.content()).isEqualTo("bb");
        assertConsistent();
    }

    @Test
    void titleOnlyUpdateKeepsContent() {
        Document document = document(category("메모").id(), "a", "본문");
        Document updated = store().updateDocument(update(document.id(), 1, titleChange("abc"), LIMITS));

        assertThat(updated.sizeBytes()).isEqualTo(document.sizeBytes() + 2);
        assertThat(store().findDocument(account, document.id()).orElseThrow().content()).isEqualTo("본문");
        assertConsistent();
    }

    @Test
    void moveToSameCategoryKeepsCount() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "b");
        store().updateDocument(update(document.id(), 1, move(category.id()), LIMITS));
        assertThat(onlyCategory().documentCount()).isEqualTo(1);
    }

    @Test
    void deletingDocumentFreesSpace() {
        Document document = document(category("메모").id(), "a", "b");
        store().deleteDocument(account, document.id(), 1, NOW);

        assertThat(store().findDocument(account, document.id())).isEmpty();
        assertThat(store().findUsage(account)).isEqualTo(new StorageUsage(0, 0, 1, false));
        assertConsistent();
    }

    // ---- 버전 충돌

    @Test
    void staleVersionNeverOverwrites() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "원본");
        store().updateDocument(update(document.id(), 1, contentChange("둘째"), LIMITS));

        assertFails(VERSION_CONFLICT,
                () -> store().updateDocument(update(document.id(), 1, contentChange("늦음"), LIMITS)));
        assertFails(VERSION_CONFLICT, () -> store().deleteDocument(account, document.id(), 1, NOW));
        assertThat(store().findDocument(account, document.id()).orElseThrow().content()).isEqualTo("둘째");

        store().renameCategory(rename(category.id(), 1, "새 이름"));
        assertFails(VERSION_CONFLICT, () -> store().renameCategory(rename(category.id(), 1, "늦은 이름")));
        assertThat(onlyCategory().name().value()).isEqualTo("새 이름");
        assertConsistent();
    }

    // ---- 카테고리

    @Test
    void categoryNamesAreUniqueAfterNormalization() {
        Category first = category("Work");
        Category second = category("Home");

        assertFails(CATEGORY_NAME_CONFLICT, () -> category(" wORK "));
        assertFails(CATEGORY_NAME_CONFLICT, () -> store().renameCategory(rename(second.id(), 1, "WORK")));
        assertThat(store().renameCategory(rename(first.id(), 1, "WORK")).name().value()).isEqualTo("WORK");

        // 이름을 바꾸거나 지우면 이전 이름을 다시 쓸 수 있다.
        store().renameCategory(rename(second.id(), 1, "Office"));
        Category home = category("home");
        store().deleteCategory(account, home.id(), 1);
        category("HOME");
        assertConsistent();
    }

    @Test
    void nonEmptyCategoryIsNotDeleted() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "b");

        assertFails(CATEGORY_NOT_EMPTY, () -> store().deleteCategory(account, category.id(), 1));
        assertFails(CATEGORY_NOT_EMPTY, () -> store().deleteCategory(account, category.id(), 9));
        store().deleteDocument(account, document.id(), 1, NOW);
        assertFails(VERSION_CONFLICT, () -> store().deleteCategory(account, category.id(), 9));
        store().deleteCategory(account, category.id(), 1);
        assertThat(store().findCategories(account)).isEmpty();
        assertConsistent();
    }

    // ---- 한도

    @Test
    void countLimitsAreExact() {
        var limits = new DocumentHubLimits(1_000, 2, 2, 100);
        Category first = store().createCategory(create("a", "k1", limits)).value();
        store().createCategory(create("b", "k2", limits));
        assertFails(CATEGORY_LIMIT_REACHED, () -> store().createCategory(create("c", "k3", limits)));

        store().createDocument(create(first.id(), "a", "", "k1", limits));
        store().createDocument(create(first.id(), "a", "", "k2", limits));
        assertFails(DOCUMENT_LIMIT_REACHED, () -> store().createDocument(create(first.id(), "a", "", "k3", limits)));
        assertConsistent();
    }

    @Test
    void storageCanBeFilledExactlyButNotExceeded() {
        var limits = storage(10);
        Category category = category("메모");
        Document document = store().createDocument(create(category.id(), "t", "12345678", "k1", limits)).value();

        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> store().createDocument(create(category.id(), "t", "1", "k2", limits)));
        store().updateDocument(update(document.id(), 1, contentChange("123456789"), limits));
        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> store().updateDocument(update(document.id(), 2, contentChange("1234567890"), limits)));
        assertThat(store().findUsage(account).usedBytes()).isEqualTo(10);
        assertConsistent();
    }

    @Test
    void overLimitAccountCanStillReadShrinkMoveAndDelete() {
        Category category = category("메모");
        Category other = category("다른 곳");
        Document document = document(category.id(), "t", "1234567890");
        var lowered = storage(5);

        assertThat(store().findDocument(account, document.id())).isPresent();
        store().updateDocument(update(document.id(), 1, move(other.id()), lowered));
        store().updateDocument(update(document.id(), 2, contentChange("0987654321"), lowered));
        store().updateDocument(update(document.id(), 3, contentChange("123456789"), lowered));
        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> store().updateDocument(update(document.id(), 4, contentChange("1234567890"), lowered)));
        store().deleteDocument(account, document.id(), 4, NOW);
        assertConsistent();
    }

    // ---- 중복 생성 방지

    @Test
    void sameKeyReturnsFirstResult() {
        var first = store().createCategory(create("메모", "k", LIMITS));
        var again = store().createCategory(create("메모", "k", LIMITS));
        assertThat(again).isEqualTo(new Created<>(first.value(), true));

        // 카테고리 생성과 문서 생성은 같은 키를 따로 쓴다.
        var document = store().createDocument(create(first.value().id(), "a", "b", "k", LIMITS));
        assertThat(document.replayed()).isFalse();
        assertThat(store().createDocument(create(first.value().id(), "a", "b", "k", LIMITS)))
                .isEqualTo(new Created<>(document.value(), true));
        assertConsistent();
    }

    @Test
    void sameKeyWithDifferentRequestIsRejected() {
        Category category = store().createCategory(create("메모", "k", LIMITS)).value();
        store().createDocument(create(category.id(), "a", "b", "k", LIMITS));

        assertFails(IDEMPOTENCY_KEY_REUSED, () -> store().createCategory(create("다른 이름", "k", LIMITS)));
        assertFails(IDEMPOTENCY_KEY_REUSED,
                () -> store().createDocument(create(category.id(), "a", "c", "k", LIMITS)));
        assertConsistent();
    }

    @Test
    void failedCreateDoesNotConsumeTheKey() {
        Category category = category("메모");
        assertFails(STORAGE_QUOTA_EXCEEDED,
                () -> store().createDocument(create(category.id(), "a", "b", "k", storage(1))));
        assertThat(store().createDocument(create(category.id(), "a", "b", "k", LIMITS)).replayed()).isFalse();
    }

    @Test
    void expiredKeyIsIgnoredEvenIfStillStored() {
        Category category = category("메모");
        var first = create(category.id(), "a", "b", "k", LIMITS);
        Document original = store().createDocument(first).value();

        Instant expiry = first.duplicateGuard().expiresAt();
        var atExpiry = create(category.id(), "a", "b", "k", LIMITS, expiry, Optional.empty());
        assertThat(store().createDocument(create(category.id(), "a", "b", "k", LIMITS, expiry.minusMillis(1),
                Optional.empty())).value()).isEqualTo(original);
        assertThat(store().createDocument(atExpiry).replayed()).isFalse();
        assertThat(store().findDocuments(account)).hasSize(2);
    }

    @Test
    void replayAfterDeletionNeitherRevivesNorClaimsSuccess() {
        Category category = category("메모");
        Document document = store().createDocument(create(category.id(), "a", "b", "k", LIMITS)).value();
        store().deleteDocument(account, document.id(), 1, NOW);
        assertFails(DOCUMENT_NOT_FOUND, () -> store().createDocument(create(category.id(), "a", "b", "k", LIMITS)));

        Category temporary = store().createCategory(create("임시", "k", LIMITS)).value();
        store().deleteCategory(account, temporary.id(), 1);
        assertFails(CATEGORY_NOT_FOUND, () -> store().createCategory(create("임시", "k", LIMITS)));
        assertConsistent();
    }

    @Test
    void sameContentWithNewKeyIsDeduplicatedOnlyInsideTheWindow() {
        Category category = category("메모");
        Instant until = NOW.plus(Duration.ofMinutes(10));
        Document first = store().createDocument(
                create(category.id(), "a", "b", "k1", LIMITS, NOW, Optional.of(until))).value();

        var repeated = store().createDocument(
                create(category.id(), "a", "b", "k2", LIMITS, until.minusMillis(1), Optional.of(until)));
        assertThat(repeated).isEqualTo(new Created<>(first, true));
        // k2도 첫 문서에 묶여서 시간이 지난 뒤 k2를 다시 보내도 새로 만들지 않는다.
        assertThat(store().createDocument(create(category.id(), "a", "b", "k2", LIMITS, until,
                Optional.of(until.plusSeconds(600)))).value()).isEqualTo(first);

        assertThat(store().createDocument(create(category.id(), "a", "b", "k3", LIMITS, until,
                Optional.of(until.plusSeconds(600)))).replayed()).isFalse();
        // 웹처럼 이 규칙을 쓰지 않는 생성은 같은 내용을 또 만들 수 있다.
        assertThat(store().createDocument(create(category.id(), "a", "b", "k4", LIMITS)).replayed()).isFalse();
        assertConsistent();
    }

    @Test
    void sameContentIsCreatedAgainWhenTheFirstWasDeleted() {
        Category category = category("메모");
        Optional<Instant> until = Optional.of(NOW.plusSeconds(600));
        Document first = store().createDocument(create(category.id(), "a", "b", "k1", LIMITS, NOW, until)).value();
        store().deleteDocument(account, first.id(), 1, NOW);
        assertThat(store().createDocument(create(category.id(), "a", "b", "k2", LIMITS, NOW, until)).replayed())
                .isFalse();
        assertConsistent();
    }

    /** 다시 저장한 내용이 사라지면 안 된다. 그 사이 바뀐 문서를 "이미 저장됨"으로 돌려주지 않는다. */
    @Test
    void sameContentIsCreatedAgainWhenTheFirstWasChanged() {
        Category category = category("메모");
        Category other = category("다른 곳");
        Optional<Instant> until = Optional.of(NOW.plusSeconds(600));
        List<DocumentChange> changes = List.of(contentChange("고친 글"), titleChange("고친 제목"), move(other.id()));
        for (int index = 0; index < changes.size(); index++) {
            String body = "보낸 글" + index;
            Document first = store().createDocument(
                    create(category.id(), "a", body, "first" + index, LIMITS, NOW, until)).value();
            Document changed = store().updateDocument(update(first.id(), 1, changes.get(index), LIMITS));

            var again = store().createDocument(
                    create(category.id(), "a", body, "second" + index, LIMITS, NOW, until));
            assertThat(again.replayed()).isFalse();
            assertThat(again.value().id()).isNotEqualTo(first.id());
            assertThat(store().findDocument(account, again.value().id()).orElseThrow().content()).isEqualTo(body);
            assertThat(store().findDocument(account, first.id()).orElseThrow().document()).isEqualTo(changed);

            // 이후의 중복은 새 문서로 판단한다.
            assertThat(store().createDocument(create(category.id(), "a", body, "third" + index, LIMITS, NOW, until)))
                    .isEqualTo(new Created<>(again.value(), true));
            // 같은 키의 재전송은 그 키로 만든 문서의 지금 모습을 돌려준다.
            assertThat(store().createDocument(create(category.id(), "a", body, "first" + index, LIMITS, NOW, until)))
                    .isEqualTo(new Created<>(changed, true));
        }
        assertThat(store().findDocuments(account)).hasSize(2 * changes.size());
        assertConsistent();
    }

    @Test
    void duplicateIdIsReportedWithoutOverwriting() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "원본");
        var command = create(category.id(), "b", "다른 글", "other", LIMITS);
        var clash = new CreateDocumentCommand(account, Document.create(document.id(), DisplayText.documentTitle("b"),
                category.id(), command.content(), DocumentSource.WEB, NOW), command.content(),
                command.duplicateGuard(), Optional.empty(), LIMITS);
        assertThat(catchThrowableOfType(DuplicateIdException.class, () -> store().createDocument(clash))).isNotNull();

        var categoryCommand = create("새 이름", "other", LIMITS);
        assertThat(catchThrowableOfType(DuplicateIdException.class, () -> store().createCategory(
                new CreateCategoryCommand(account, Category.create(category.id(), DisplayText.categoryName("새 이름"),
                        NOW), categoryCommand.duplicateGuard(), LIMITS)))).isNotNull();
        assertThat(store().findDocument(account, document.id()).orElseThrow().content()).isEqualTo("원본");
        assertThat(onlyCategory().name().value()).isEqualTo("메모");
        assertConsistent();
    }

    // ---- 다른 계정

    @Test
    void otherAccountsResourcesLookAbsent() {
        Category category = category("메모");
        Document document = store().createDocument(create(category.id(), "a", "b", "k", LIMITS)).value();
        AccountId stranger = new AccountId(UUID.randomUUID());
        var change = contentChange("x");

        assertThat(store().findCategories(stranger)).isEmpty();
        assertThat(store().findDocuments(stranger)).isEmpty();
        assertThat(store().findDocument(stranger, document.id())).isEmpty();
        assertThat(store().findUsage(stranger)).isEqualTo(StorageUsage.EMPTY);
        assertFails(DOCUMENT_NOT_FOUND, () -> store().updateDocument(
                new UpdateDocumentCommand(stranger, document.id(), 1, change, LIMITS, NOW)));
        assertFails(DOCUMENT_NOT_FOUND, () -> store().deleteDocument(stranger, document.id(), 1, NOW));
        assertFails(CATEGORY_NOT_FOUND, () -> store().renameCategory(
                new RenameCategoryCommand(stranger, category.id(), 1, DisplayText.categoryName("x"), NOW)));
        assertFails(CATEGORY_NOT_FOUND, () -> store().deleteCategory(stranger, category.id(), 1));

        var intoForeignCategory = create(category.id(), "a", "b", "k", LIMITS);
        assertFails(CATEGORY_NOT_FOUND, () -> store().createDocument(new CreateDocumentCommand(stranger,
                intoForeignCategory.document(), intoForeignCategory.content(), intoForeignCategory.duplicateGuard(),
                Optional.empty(), LIMITS)));

        // 남의 카테고리로 옮길 수도 없다.
        var foreign = create("남의 것", "k", LIMITS);
        Category strangers = store().createCategory(
                new CreateCategoryCommand(stranger, foreign.category(), foreign.duplicateGuard(), LIMITS)).value();
        assertFails(CATEGORY_NOT_FOUND,
                () -> store().updateDocument(update(document.id(), 1, move(strangers.id()), LIMITS)));

        assertThat(store().findDocument(account, document.id()).orElseThrow().document()).isEqualTo(document);
        assertConsistent();
    }

    // ---- 계정 닫힘

    @Test
    void closedAccountRejectsEveryWriteButKeepsReads() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "b");
        close(account);

        assertFails(DOCUMENT_HUB_CLOSED, () -> store().createCategory(create("새것", "n", LIMITS)));
        assertFails(DOCUMENT_HUB_CLOSED, () -> store().renameCategory(rename(category.id(), 9, "새것")));
        assertFails(DOCUMENT_HUB_CLOSED, () -> store().deleteCategory(account, category.id(), 9));
        assertFails(DOCUMENT_HUB_CLOSED,
                () -> store().createDocument(create(category.id(), "a", "b", "n", storage(1))));
        assertFails(DOCUMENT_HUB_CLOSED,
                () -> store().updateDocument(update(document.id(), 9, contentChange("큰 내용"), storage(1))));
        assertFails(DOCUMENT_HUB_CLOSED,
                () -> store().updateDocument(update(document.id(), 1, contentChange(""), LIMITS)));
        assertFails(DOCUMENT_HUB_CLOSED, () -> store().deleteDocument(account, document.id(), 1, NOW));
        assertThat(store().findDocuments(account)).containsExactly(document);
        assertThat(store().findUsage(account).closed()).isTrue();
        assertConsistent();
    }

    @Test
    void accountClosedBeforeFirstUseStaysClosed() {
        close(account);
        assertFails(DOCUMENT_HUB_CLOSED, () -> category("메모"));
        assertThat(store().findCategories(account)).isEmpty();
    }

    // ---- 오류 순서

    @Test
    void errorsFollowTheDocumentedOrder() {
        Category category = category("메모");
        Document document = document(category.id(), "a", "b");
        CategoryId missing = new CategoryId(UUID.randomUUID());
        var tight = new DocumentHubLimits(1, 1, 1, 100);
        var full = storage(1);

        assertFails(DOCUMENT_LIMIT_REACHED, () -> store().createDocument(create(missing, "a", "b", "n", tight)));
        assertFails(STORAGE_QUOTA_EXCEEDED, () -> store().createDocument(create(missing, "a", "b", "n", full)));
        assertFails(CATEGORY_NOT_FOUND, () -> store().createDocument(create(missing, "a", "b", "n", LIMITS)));
        assertFails(CATEGORY_LIMIT_REACHED, () -> store().createCategory(create("메모", "n", tight)));

        var growAndMove = new DocumentChange(Optional.empty(), Optional.of(missing), Optional.of(content("bbb")));
        assertFails(DOCUMENT_NOT_FOUND, () -> store().updateDocument(
                update(new DocumentId(UUID.randomUUID()), 9, growAndMove, full)));
        assertFails(STORAGE_QUOTA_EXCEEDED, () -> store().updateDocument(update(document.id(), 9, growAndMove, full)));
        assertFails(VERSION_CONFLICT, () -> store().updateDocument(update(document.id(), 9, growAndMove, LIMITS)));
        assertFails(CATEGORY_NOT_FOUND, () -> store().updateDocument(update(document.id(), 1, growAndMove, LIMITS)));

        category("다른 것");
        assertFails(VERSION_CONFLICT, () -> store().renameCategory(rename(category.id(), 9, "다른 것")));
        assertConsistent();
    }

    // ---- 동시 실행

    @Test
    void concurrentCreatesNeverExceedStorage() throws Exception {
        for (int round = 0; round < 20; round++) {
            AccountFixture fixture = new AccountFixture();
            var limits = storage(35);
            // 하나가 10바이트라서 20개 중 3개만 들어간다.
            assertOnlyThreeFit(fixture, race(20, index -> () -> fixture.create("t", "123456789", "k" + index, limits)),
                    STORAGE_QUOTA_EXCEEDED);
        }
    }

    @Test
    void concurrentCreatesNeverExceedDocumentCount() throws Exception {
        for (int round = 0; round < 20; round++) {
            AccountFixture fixture = new AccountFixture();
            var limits = new DocumentHubLimits(1_000, 30, 3, 100);
            assertOnlyThreeFit(fixture, race(20, index -> () -> fixture.create("t", "", "k" + index, limits)),
                    DOCUMENT_LIMIT_REACHED);
        }
    }

    private void assertOnlyThreeFit(AccountFixture fixture, List<Outcome> raced, DocumentHubErrorCode refusal) {
        // 경쟁 직후: 성공이라고 답한 문서는 서로 다르고 모두 저장돼 있으며, 저장된 문서는 한도를 넘지 않는다.
        assertThat(store().findDocuments(fixture.account)).hasSizeLessThanOrEqualTo(3)
                .containsAll(createdDocuments(raced));
        assertThat(createdDocuments(raced)).doesNotHaveDuplicates();
        assertRefusedOnlyWith(raced, refusal);
        assertConsistent(fixture.account);

        List<Outcome> settled = resendRejected(raced);
        assertThat(createdDocuments(settled)).hasSize(3).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(store().findDocuments(fixture.account));
        assertRefusedOnlyWith(settled, refusal);
        assertConsistent(fixture.account);
    }

    @Test
    void concurrentRequestsWithTheSameKeyCreateOneDocument() throws Exception {
        for (int round = 0; round < 20; round++) {
            AccountFixture fixture = new AccountFixture();
            var raced = race(20, index -> () -> fixture.create("t", "b", "same", LIMITS));
            assertThat(store().findDocuments(fixture.account)).hasSizeLessThanOrEqualTo(1)
                    .containsAll(createdDocuments(raced));
            assertRefusedOnlyWith(raced);
            assertConsistent(fixture.account);

            List<Outcome> settled = resendRejected(raced);
            assertThat(settled).allMatch(Outcome::succeeded);
            assertThat(store().findDocuments(fixture.account)).hasSize(1);
            assertThat(createdDocuments(settled)).containsOnly(store().findDocuments(fixture.account).getFirst());
            assertConsistent(fixture.account);
        }
    }

    @Test
    void concurrentUpdatesOfOneVersionHaveOneWinner() throws Exception {
        for (int round = 0; round < 20; round++) {
            AccountFixture fixture = new AccountFixture();
            Document document = fixture.create("t", "b", "k", LIMITS).value();
            var raced = race(10, index -> () -> store().updateDocument(new UpdateDocumentCommand(fixture.account,
                    document.id(), 1, contentChange("글" + index), LIMITS, NOW)));
            assertThat(raced).filteredOn(Outcome::succeeded).hasSizeLessThanOrEqualTo(1);
            assertRefusedOnlyWith(raced, VERSION_CONFLICT);
            assertConsistent(fixture.account);

            List<Outcome> settled = resendRejected(raced);
            assertRefusedOnlyWith(settled, VERSION_CONFLICT);
            var winners = settled.stream().filter(Outcome::succeeded).map(Outcome::value).toList();
            // 거부됐지만 이미 반영된 요청을 다시 보내면 버전 충돌이다. 그래서 거부가 있었을 때만 승자가 없을 수 있다.
            assertThat(winners).hasSizeLessThanOrEqualTo(1);
            if (raced.stream().noneMatch(Outcome::rejected)) {
                assertThat(winners).hasSize(1);
            }
            Document current = store().findDocument(fixture.account, document.id()).orElseThrow().document();
            assertThat(current.version()).as("정확히 한 번 반영").isEqualTo(2);
            assertThat(winners).allMatch(current::equals);
            assertConsistent(fixture.account);
        }
    }

    @Test
    void categoryDeletionRacingWithCreateAndMoveLeavesNoOrphan() throws Exception {
        for (int round = 0; round < 100; round++) {
            AccountFixture fixture = new AccountFixture();
            CategoryId target = fixture.category("지울 곳");
            Document movable = fixture.create("t", "b", "movable", LIMITS).value();

            var raced = race(3, index -> switch (index) {
                case 0 -> () -> {
                    store().deleteCategory(fixture.account, target, 1);
                    return null;
                };
                case 1 -> () -> store().createDocument(
                        create(fixture.account, target, "t", "b", "new", LIMITS, NOW, Optional.empty()));
                default -> () -> store().updateDocument(new UpdateDocumentCommand(fixture.account, movable.id(), 1,
                        move(target), LIMITS, NOW));
            });
            assertRefusedOnlyWith(raced, CATEGORY_NOT_EMPTY, CATEGORY_NOT_FOUND);
            assertConsistent(fixture.account);

            List<Outcome> settled = resendRejected(raced);
            if (raced.stream().anyMatch(Outcome::rejected)) {
                // 이미 반영된 이동을 다시 보내면 버전 충돌이다.
                assertRefusedOnlyWith(settled, CATEGORY_NOT_EMPTY, CATEGORY_NOT_FOUND, VERSION_CONFLICT);
            }
            assertConsistent(fixture.account);
        }
    }

    @Test
    void randomOperationsKeepCountsEqualToRealContents() {
        var random = new Random(633);
        var limits = new DocumentHubLimits(400, 4, 12, 100);
        int succeeded = 0;
        for (int step = 0; step < 1_000; step++) {
            List<Category> categories = store().findCategories(account);
            List<Document> documents = store().findDocuments(account);
            CategoryId categoryId = categories.isEmpty() ? new CategoryId(UUID.randomUUID())
                    : categories.get(random.nextInt(categories.size())).id();
            DocumentId documentId = documents.isEmpty() ? new DocumentId(UUID.randomUUID())
                    : documents.get(random.nextInt(documents.size())).id();
            int version = documents.stream().filter(document -> document.id().equals(documentId))
                    .map(Document::version).findFirst().orElse(1) + (random.nextInt(10) == 0 ? 1 : 0);
            String body = "가".repeat(random.nextInt(30));
            String key = "k" + step;
            int action = random.nextInt(10);
            try {
                switch (action) {
                    case 0, 1 -> store().createCategory(create("c" + random.nextInt(6), key, limits));
                    case 2 -> store().deleteCategory(account, categoryId, 1);
                    case 3, 4, 5 -> store().createDocument(create(categoryId, "t" + step, body, key, limits));
                    case 6 -> store().updateDocument(update(documentId, version, contentChange(body), limits));
                    case 7 -> store().updateDocument(update(documentId, version, move(categoryId), limits));
                    case 8 -> store().updateDocument(update(documentId, version, titleChange("제목" + step), limits));
                    default -> store().deleteDocument(account, documentId, version, NOW);
                }
                succeeded++;
            } catch (DocumentHubException expected) {
                // 실패한 동작도 상태를 바꾸지 않아야 한다. 아래에서 매번 확인한다.
            }
            assertConsistent();
            assertThat(store().findUsage(account).usedBytes()).isLessThanOrEqualTo(limits.maxStorageBytes());
        }
        assertThat(succeeded).isGreaterThan(300);
    }

    // ---- 도우미

    private void assertConsistent() {
        assertConsistent(account);
    }

    /** 사용량과 카테고리별 문서 수가 실제 저장된 내용과 같고, 없는 카테고리에 속한 문서가 없다. */
    private void assertConsistent(AccountId accountId) {
        List<Document> documents = store().findDocuments(accountId);
        List<Category> categories = store().findCategories(accountId);
        StorageUsage usage = store().findUsage(accountId);
        long realBytes = 0;
        for (Document document : documents) {
            String body = store().findDocument(accountId, document.id()).orElseThrow().content();
            long size = document.title().value().getBytes(StandardCharsets.UTF_8).length
                    + body.getBytes(StandardCharsets.UTF_8).length;
            assertThat(document.sizeBytes()).isEqualTo(size);
            realBytes += size;
        }
        assertThat(usage.usedBytes()).isEqualTo(realBytes);
        assertThat(usage.documentCount()).isEqualTo(documents.size());
        assertThat(usage.categoryCount()).isEqualTo(categories.size());
        assertThat(categories).extracting(Category::id).containsAll(
                documents.stream().map(Document::categoryId).toList());
        assertThat(categories).allSatisfy(category -> assertThat((long) category.documentCount()).isEqualTo(
                documents.stream().filter(document -> document.categoryId().equals(category.id())).count()));
    }

    private static void assertFails(DocumentHubErrorCode code, Runnable action) {
        var failure = catchThrowableOfType(DocumentHubException.class, action::run);
        assertThat(failure).as("expected %s", code).isNotNull();
        assertThat(failure.code()).isEqualTo(code);
    }

    private Category category(String name) {
        return store().createCategory(create(name, "category-" + UUID.randomUUID(), LIMITS)).value();
    }

    private Document document(CategoryId categoryId, String title, String body) {
        return store().createDocument(create(categoryId, title, body, "document-" + UUID.randomUUID(), LIMITS))
                .value();
    }

    private Category onlyCategory() {
        assertThat(store().findCategories(account)).hasSize(1);
        return store().findCategories(account).getFirst();
    }

    /** 기본 문서함은 이름으로 하나만 생긴다. 같은 이름의 두 번째 생성은 이름 충돌이다(계약 §3.1). */
    @Test
    void defaultCategoryIsUniqueByName() {
        store().createDefaultCategory(account, Category.create(new CategoryId(UUID.randomUUID()),
                DisplayText.categoryName("내 문서"), NOW), LIMITS);
        assertFails(CATEGORY_NAME_CONFLICT, () -> store().createDefaultCategory(account,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName(" 내  문서 "), NOW), LIMITS));
        assertThat(store().findCategories(account)).hasSize(1);
        assertConsistent();
    }

    /** 기본 문서함 생성도 카테고리 한도와 닫힌 계정을 먼저 확인하고, 실패하면 아무것도 남기지 않는다. */
    @Test
    void defaultCategoryRespectsTheLimitAndTheClosedAccount() {
        var limits = new DocumentHubLimits(10_485_760L, 1, 200, 102_400);
        store().createCategory(create("다른 곳", "fill", limits));
        assertFails(CATEGORY_LIMIT_REACHED, () -> store().createDefaultCategory(account,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName("내 문서"), NOW), limits));
        assertThat(store().findCategories(account)).hasSize(1);

        close(account);
        assertFails(DOCUMENT_HUB_CLOSED, () -> store().createDefaultCategory(account,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName("내 문서"), NOW), LIMITS));
    }

    /** 재전송 확인은 앞선 문서를 돌려주고, 지문이 다르면 거부하고, 없는 키는 비어 있다. */
    @Test
    void replayReturnsTheEarlierDocumentOnlyForTheSameRequest() {
        Category category = store().createCategory(create("메모", "rc", LIMITS)).value();
        var command = create(category.id(), "재전송", "본문", "replay-key", LIMITS);
        Document document = store().createDocument(command).value();

        assertThat(store().replayDocument(account, command.duplicateGuard(), NOW))
                .isEqualTo(Optional.of(new Created<>(document, true)));
        assertFails(IDEMPOTENCY_KEY_REUSED, () -> store().replayDocument(account,
                new DuplicateGuard(command.duplicateGuard().keyHash(), "다른 지문",
                        command.duplicateGuard().expiresAt()), NOW));
        assertThat(store().replayDocument(account,
                new DuplicateGuard("hash-of-unused", "x", NOW.plus(Duration.ofHours(24))), NOW)).isEmpty();
    }

    /** 기본 문서함 동시 생성 스물다섯 건 중 카테고리는 하나만 생기고, 나머지는 이름 충돌로 거부된다. */
    @Test
    void concurrentDefaultLibraryCreatesYieldOneCategory() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(25);
        CyclicBarrier start = new CyclicBarrier(25);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            results.add(pool.submit(() -> {
                start.await();
                try {
                    store().createDefaultCategory(account, Category.create(new CategoryId(UUID.randomUUID()),
                            DisplayText.categoryName("내 문서"), NOW), LIMITS);
                    return true;
                } catch (DocumentHubException refused) {
                    assertThat(refused.code()).isIn(CATEGORY_NAME_CONFLICT, TEMPORARILY_UNAVAILABLE);
                    return false;
                }
            }));
        }
        int created = 0;
        for (Future<Boolean> result : results) {
            created += result.get() ? 1 : 0;
        }
        pool.shutdownNow();
        assertThat(created).isLessThanOrEqualTo(1);
        // 거부된 쪽을 다시 보내면 정확히 하나가 남는다.
        try {
            store().createDefaultCategory(account, Category.create(new CategoryId(UUID.randomUUID()),
                    DisplayText.categoryName("내 문서"), NOW), LIMITS);
        } catch (DocumentHubException alreadyThere) {
            assertThat(alreadyThere.code()).isEqualTo(CATEGORY_NAME_CONFLICT);
        }
        assertThat(store().findCategories(account)).hasSize(1);
        assertConsistent();
    }

    /** 카테고리 29개에서 기본 문서함과 일반 카테고리가 마지막 자리를 다툰다. 자리는 하나이고 나머지는 한도 오류다. */
    @Test
    void defaultLibraryAndOrdinaryCategoryRaceForTheLastSlot() throws Exception {
        for (int i = 0; i < 29; i++) {
            store().createCategory(create("분류" + i, "seed" + i, LIMITS));
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        Future<String> ordinary = pool.submit(() -> {
            start.await();
            return outcomeOf(() -> store().createCategory(create("일반", "ord", LIMITS)));
        });
        Future<String> library = pool.submit(() -> {
            start.await();
            return outcomeOf(() -> {
                store().createDefaultCategory(account, Category.create(
                        new CategoryId(UUID.randomUUID()), DisplayText.categoryName("내 문서"), NOW), LIMITS);
                return null;
            });
        });
        List<String> outcomes = List.of(ordinary.get(), library.get());
        pool.shutdownNow();
        assertThat(outcomes).allMatch(outcome -> outcome.equals("OK") || outcome.equals("CATEGORY_LIMIT_REACHED")
                || outcome.equals("TEMPORARILY_UNAVAILABLE"));
        assertThat(outcomes.stream().filter("OK"::equals).count()).isLessThanOrEqualTo(1);
        assertThat(store().findCategories(account)).hasSizeLessThanOrEqualTo(30);
        if (!outcomes.contains("TEMPORARILY_UNAVAILABLE")) {
            assertThat(outcomes).containsExactlyInAnyOrder("OK", "CATEGORY_LIMIT_REACHED");
            assertThat(store().findCategories(account)).hasSize(30);
        }
        assertConsistent();
    }

    /** 한도를 현재 사용량 아래로 낮추면 새 저장과 카테고리 만들기는 거절되고, 읽기와 다운로드는 그대로다. */
    @Test
    void loweredLimitRefusesNewDocumentsButKeepsReadsAndDownloads() {
        Category category = category("읽기");
        Document document = document(category.id(), "남은 글", "본문");
        var lowered = new DocumentHubLimits(1, 1, 1, 5);

        assertThat(store().findDocument(account, document.id()).orElseThrow().content()).isEqualTo("본문");
        assertThat(store().findDocuments(account)).containsExactly(document);
        assertFails(DOCUMENT_LIMIT_REACHED, () -> store().createDocument(create(category.id(), "새", "x", "low-1", lowered)));
        assertFails(CATEGORY_LIMIT_REACHED, () -> store().createCategory(create("새 분류", "low-2", lowered)));
        assertFails(CATEGORY_LIMIT_REACHED, () -> store().createDefaultCategory(account, Category.create(
                new CategoryId(UUID.randomUUID()), DisplayText.categoryName("내 문서"), NOW), lowered));
        assertThat(store().findDocuments(account)).containsExactly(document);
        assertConsistent();
    }

    /** 계정 B는 계정 A의 문서, 카테고리, 같은 요청 번호에 닿지 못한다. 같은 키라도 계정이 다르면 별개 요청이다. */
    @Test
    void anotherAccountCannotReachDocumentsCategoriesOrKeys() {
        Category category = category("A의 것");
        Document document = document(category.id(), "A의 글", "비밀");
        var other = new AccountId(UUID.randomUUID());

        assertThat(store().findDocument(other, document.id())).isEmpty();
        assertThat(store().findCategories(other)).isEmpty();
        assertFails(CATEGORY_NOT_FOUND, () -> store().createDocument(new CreateDocumentCommand(other,
                Document.create(new DocumentId(UUID.randomUUID()), DisplayText.documentTitle("B"), category.id(),
                        MarkdownContent.of("", LIMITS), DocumentSource.WEB, NOW),
                MarkdownContent.of("", LIMITS), new DuplicateGuard("hash-of-" + "same", "b", NOW.plus(Duration.ofHours(24))),
                Optional.empty(), LIMITS)));
        // 같은 키를 계정 B가 쓰면 계정 A의 결과를 돌려주지 않고 새로 만든다.
        Created<Category> mine = store().createCategory(create("B의 것", "same", LIMITS));
        assertThat(mine.replayed()).isFalse();
        assertThat(mine.value().id()).isNotEqualTo(category.id());
        assertThat(store().findDocument(account, document.id())).isPresent();
        assertConsistent();
    }

    /**
     * 같은 요청 번호와 같은 지문이라도 계정이 다르면 별개 요청이다. 상대 계정의 결과를 재전송으로 돌려주지 않고,
     * 각자 자기 문서를 새로 만든다. 이 확인이 없으면 한 계정의 키가 다른 계정의 쓰기를 가로챌 수 있다.
     */
    @Test
    void theSameRequestKeyIsIsolatedPerAccount() {
        var other = new AccountId(UUID.randomUUID());
        Category mine = store().createCategory(create("A 카테고리", "iso-cat", LIMITS)).value();
        Category theirs = store().createCategory(createCategory(other, "B 카테고리", "iso-cat", LIMITS)).value();
        var mineCommand = create(mine.id(), "같은 제목", "같은 본문", "iso-doc", LIMITS);
        Document myDocument = store().createDocument(mineCommand).value();

        // 계정 B가 같은 키로 보내면 A의 재전송이 아니므로 빈 결과다.
        assertThat(store().replayDocument(other, mineCommand.duplicateGuard(), NOW)).isEmpty();
        // 계정 B가 같은 키로 쓰면 새 문서가 생기고, A의 문서는 그대로 남는다.
        Created<Document> theirDocument = store().createDocument(create(other, theirs.id(), "같은 제목", "같은 본문",
                "iso-doc", LIMITS, NOW, Optional.empty()));
        assertThat(theirDocument.replayed()).isFalse();
        assertThat(theirDocument.value().id()).isNotEqualTo(myDocument.id());
        assertThat(store().findDocument(account, myDocument.id())).isPresent();
        assertConsistent();
    }

    private CreateCategoryCommand create(String name, String key, DocumentHubLimits limits) {
        return createCategory(account, name, key, limits);
    }

    /** 결과를 문자열로 돌려준다. 업무 거절은 코드 이름으로 남긴다. */
    private static String outcomeOf(java.util.concurrent.Callable<?> action) {
        try {
            action.call();
            return "OK";
        } catch (DocumentHubException refused) {
            return refused.code().name();
        } catch (Exception unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    private static CreateCategoryCommand createCategory(AccountId accountId, String name, String key,
                                                        DocumentHubLimits limits) {
        return new CreateCategoryCommand(accountId,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName(name), NOW),
                new DuplicateGuard("hash-of-" + key, name, NOW.plus(Duration.ofHours(24))), limits);
    }

    private CreateDocumentCommand create(CategoryId categoryId, String title, String body, String key,
                                         DocumentHubLimits limits) {
        return create(categoryId, title, body, key, limits, NOW, Optional.empty());
    }

    private CreateDocumentCommand create(CategoryId categoryId, String title, String body, String key,
                                         DocumentHubLimits limits, Instant now, Optional<Instant> sameContentUntil) {
        return create(account, categoryId, title, body, key, limits, now, sameContentUntil);
    }

    private static CreateDocumentCommand create(AccountId accountId, CategoryId categoryId, String title, String body,
                                                String key, DocumentHubLimits limits, Instant now,
                                                Optional<Instant> sameContentUntil) {
        MarkdownContent content = content(body);
        return new CreateDocumentCommand(accountId,
                Document.create(new DocumentId(UUID.randomUUID()), DisplayText.documentTitle(title), categoryId,
                        content, DocumentSource.WEB, now), content,
                new DuplicateGuard("hash-of-" + key, categoryId.value() + "/" + title + "/" + body,
                        now.plus(Duration.ofHours(24))), sameContentUntil, limits);
    }

    private UpdateDocumentCommand update(DocumentId id, int version, DocumentChange change, DocumentHubLimits limits) {
        return new UpdateDocumentCommand(account, id, version, change, limits, NOW);
    }

    private RenameCategoryCommand rename(CategoryId id, int version, String name) {
        return new RenameCategoryCommand(account, id, version, DisplayText.categoryName(name), NOW);
    }

    private static DocumentChange titleChange(String title) {
        return new DocumentChange(Optional.of(DisplayText.documentTitle(title)), Optional.empty(), Optional.empty());
    }

    private static DocumentChange contentChange(String body) {
        return new DocumentChange(Optional.empty(), Optional.empty(), Optional.of(content(body)));
    }

    private static DocumentChange move(CategoryId categoryId) {
        return new DocumentChange(Optional.empty(), Optional.of(categoryId), Optional.empty());
    }

    private static MarkdownContent content(String body) {
        return MarkdownContent.of(body, LIMITS);
    }

    private static DocumentHubLimits storage(long bytes) {
        return new DocumentHubLimits(bytes, LIMITS.maxCategories(), LIMITS.maxDocuments(), LIMITS.maxContentBytes());
    }

    private interface Action {
        Callable<Object> at(int index);
    }

    private record Outcome(Object value, DocumentHubErrorCode code, Callable<Object> request) {

        boolean succeeded() {
            return code == null;
        }

        /** 반영됐는지 알 수 없는 거부. */
        boolean rejected() {
            return code == TEMPORARILY_UNAVAILABLE;
        }
    }

    private static List<Document> createdDocuments(List<Outcome> outcomes) {
        return outcomes.stream().filter(Outcome::succeeded)
                .map(outcome -> (Document) ((Created<?>) outcome.value()).value()).toList();
    }

    /** 일시 거부는 {@link #resendRejected}가 따로 확인한다. */
    private static void assertRefusedOnlyWith(List<Outcome> outcomes, DocumentHubErrorCode... codes) {
        assertThat(outcomes.stream().filter(outcome -> !outcome.succeeded() && !outcome.rejected())
                .map(Outcome::code)).isSubsetOf(codes);
    }

    /** 일시 거부된 요청을 경쟁이 끝난 뒤 하나씩 그대로 다시 보낸다. 이때는 반드시 확정된 결과가 나와야 한다. */
    private List<Outcome> resendRejected(List<Outcome> raced) {
        if (!mayRejectUnderContention()) {
            assertThat(raced).noneMatch(Outcome::rejected);
        }
        List<Outcome> settled = new ArrayList<>();
        for (Outcome outcome : raced) {
            settled.add(outcome.rejected() ? attempt(outcome.request()) : outcome);
        }
        assertThat(settled).noneMatch(Outcome::rejected);
        return settled;
    }

    /** 문서 허브 오류가 아닌 실패는 시험 실패다. */
    private static Outcome attempt(Callable<Object> request) {
        try {
            return new Outcome(request.call(), null, request);
        } catch (DocumentHubException failure) {
            return new Outcome(null, failure.code(), request);
        } catch (Exception unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    /** 모두 준비된 뒤 한꺼번에 시작한다. */
    private static List<Outcome> race(int count, Action action) throws Exception {
        CyclicBarrier start = new CyclicBarrier(count);
        List<Callable<Outcome>> tasks = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            Callable<Object> request = action.at(index);
            tasks.add(() -> {
                start.await();
                return attempt(request);
            });
        }
        Collections.shuffle(tasks);
        try (ExecutorService executor = Executors.newFixedThreadPool(count)) {
            List<Outcome> outcomes = new ArrayList<>();
            for (Future<Outcome> future : executor.invokeAll(tasks)) {
                outcomes.add(future.get());
            }
            return outcomes;
        }
    }

    /** 경쟁 시험 한 판에 쓰는 새 계정. */
    private final class AccountFixture {

        private final AccountId account = new AccountId(UUID.randomUUID());
        private final CategoryId home = category("기본");

        private CategoryId category(String name) {
            return store().createCategory(createCategory(account, name, name, LIMITS)).value().id();
        }

        private Created<Document> create(String title, String body, String key, DocumentHubLimits limits) {
            return store().createDocument(DocumentHubStoreContractTest.create(account, home, title, body, key,
                    limits, NOW, Optional.empty()));
        }
    }
}
