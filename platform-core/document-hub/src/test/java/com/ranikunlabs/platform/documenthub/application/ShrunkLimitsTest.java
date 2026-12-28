package com.ranikunlabs.platform.documenthub.application;

import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.CATEGORY_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_LIMIT_REACHED;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.DOCUMENT_TOO_LARGE;
import static com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode.STORAGE_QUOTA_EXCEEDED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.application.DocumentService.DocumentEdit;
import com.ranikunlabs.platform.documenthub.application.DocumentService.NewDocument;
import com.ranikunlabs.platform.documenthub.application.SearchService.Query;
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

/**
 * 한도를 승인값보다 줄인 뒤의 규칙(계약 §3.1, §4, §5). 이미 한도를 넘은 계정도 읽기, 다운로드, 삭제, 이름 변경,
 * 이동은 되고, 새 저장과 늘리는 수정만 거부된다.
 */
class ShrunkLimitsTest {

    private static final DocumentHubLimits APPROVED = DocumentHubLimits.APPROVED_CEILING;
    /** 승인값으로 채운 뒤 아래 값으로 줄인다. 이미 모든 항목이 넘은 상태다. */
    private static final DocumentHubLimits SHRUNK = new DocumentHubLimits(10, 1, 1, 5);

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final InMemoryDocumentHubStore store = new InMemoryDocumentHubStore();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);

    /** 승인값으로 카테고리 셋과 문서 넷을 만든 뒤, 줄인 한도로 서비스를 다시 만든다. */
    @Test
    void anOverLimitAccountStillReadsDownloadsDeletesRenamesAndMoves() {
        var seeded = services(APPROVED);
        CategoryId first = seeded.categories.create(account, "첫째", "c1").value().id();
        CategoryId second = seeded.categories.create(account, "둘째", "c2").value().id();
        Document kept = seeded.documents.create(account, web(first, "보존"), "d1").value();
        seeded.documents.create(account, web(first, "둘"), "d2");
        seeded.documents.create(account, web(second, "셋"), "d3");
        Document doomed = seeded.documents.create(account, web(second, "넷"), "d4").value();
        var shrunk = services(SHRUNK);

        assertThat(shrunk.documents.get(account, kept.id()).content()).isEqualTo("");
        assertThat(shrunk.categories.list(account)).hasSize(2);
        assertThat(shrunk.search.search(account, new Query(null, null, null, null)).items()).hasSize(4);
        assertThat(shrunk.usage.get(account).state()).isEqualTo(UsageState.FULL);

        // 이름 변경과 카테고리 이동(본문 그대로)은 늘리는 것이 없으므로 된다.
        Category renamed = shrunk.categories.rename(account, first, "바뀐이름", 1);
        assertThat(renamed.name().value()).isEqualTo("바뀐이름");
        Document moved = shrunk.documents.update(account, kept.id(),
                new DocumentEdit(null, second, null), kept.version());
        assertThat(moved.categoryId()).isEqualTo(second);

        // 제목을 줄이는 수정도 늘어나지 않으므로 된다.
        Document shorterTitle = shrunk.documents.update(account, doomed.id(),
                new DocumentEdit("짧", null, null), doomed.version());
        assertThat(shorterTitle.title().value()).isEqualTo("짧");

        // 삭제는 줄어드는 쪽이다. 비운 카테고리도 지울 수 있다.
        shrunk.documents.delete(account, doomed.id(), shorterTitle.version());
        shrunk.documents.delete(account, kept.id(), moved.version());
        assertThat(shrunk.search.search(account, new Query(null, null, null, null)).items()).hasSize(2);
    }

    @Test
    void newWritesAreRefusedWhileOverLimitButABodyThatFitsTheNewCapIsAccepted() {
        var seeded = services(APPROVED);
        CategoryId category = seeded.categories.create(account, "메모", "c1").value().id();
        Document document = seeded.documents.create(account, web(category, "a"), "d1").value();
        var shrunk = services(SHRUNK);

        assertFailure(DOCUMENT_LIMIT_REACHED, () -> shrunk.documents.create(account, web(category, "b"), "d2"));
        assertFailure(CATEGORY_LIMIT_REACHED, () -> shrunk.categories.create(account, "새것", "c2"));

        // 본문을 새 문서당 한도(5바이트) 이하로 줄이는 수정은 가능하다. 늘리는 수정은 용량에서 막힌다.
        Document smaller = shrunk.documents.update(account, document.id(),
                new DocumentEdit(null, null, "짧"), document.version());
        assertThat(smaller.sizeBytes()).isLessThanOrEqualTo(SHRUNK.maxStorageBytes());
        assertFailure(DOCUMENT_TOO_LARGE, () -> shrunk.documents.update(account, document.id(),
                new DocumentEdit(null, null, "여섯글자이상입니다"), smaller.version()));
        assertFailure(STORAGE_QUOTA_EXCEEDED, () -> shrunk.documents.update(account, document.id(),
                new DocumentEdit("이 제목은 계정 용량 열 바이트를 넘는다", null, null), smaller.version()));
    }

    /** 동시 저장 스물다섯 건이 줄인 개수 한도를 넘지 않는다. 같은 계정의 쓰기는 하나씩 판정된다. */
    @Test
    void concurrentCreatesNeverExceedTheShrunkDocumentCount() throws Exception {
        var limits = new DocumentHubLimits(10_485_760L, 30, 3, 102_400);
        var seeded = services(limits);
        CategoryId category = seeded.categories.create(account, "메모", "c0").value().id();

        int threads = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int n = i;
            results.add(pool.submit(() -> {
                start.await();
                try {
                    seeded.documents.create(account, web(category, "문서" + n), "race-" + n);
                    return true;
                } catch (DocumentHubException refused) {
                    assertThat(refused.code()).isEqualTo(DOCUMENT_LIMIT_REACHED);
                    return false;
                }
            }));
        }
        start.countDown();
        int created = 0;
        for (Future<Boolean> result : results) {
            created += result.get() ? 1 : 0;
        }
        pool.shutdownNow();

        assertThat(created).isEqualTo(3);
        assertThat(store.findDocuments(account)).hasSize(3);
    }

    /** 계정 용량을 두 문서 분량으로 줄이면 세 번째 저장만 막힌다. 증가량이 남은 용량보다 크면 거부된다. */
    @Test
    void storageCapacityStaysAtomicUnderTheShrunkByteCap() {
        var seeded = services(APPROVED);
        CategoryId category = seeded.categories.create(account, "메모", "c1").value().id();
        Document one = seeded.documents.create(account, web(category, "문서"), "s1").value();
        long size = one.sizeBytes();
        var shrunk = services(new DocumentHubLimits(size * 2, 30, 200, 102_400));

        shrunk.documents.create(account, web(category, "문서"), "s2");
        assertFailure(STORAGE_QUOTA_EXCEEDED, () -> shrunk.documents.create(account, web(category, "문서"), "s3"));
        // 거부된 저장은 용량을 바꾸지 않는다. 남은 것은 두 문서 분량이다.
        assertThat(store.findUsage(account).usedBytes()).isEqualTo(size * 2);
    }

    private record Services(DocumentService documents, CategoryService categories, SearchService search,
                            UsageService usage) {
    }

    private Services services(DocumentHubLimits limits) {
        return new Services(new DocumentService(store, UUID::randomUUID, clock, limits),
                new CategoryService(store, UUID::randomUUID, clock, limits), new SearchService(store),
                new UsageService(store, limits));
    }

    private static NewDocument web(CategoryId category, String title) {
        return new NewDocument(title, category, "", DocumentSource.WEB);
    }

    private static void assertFailure(DocumentHubErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(DocumentHubException.class,
                refused -> assertThat(refused.code()).isEqualTo(code));
    }
}
