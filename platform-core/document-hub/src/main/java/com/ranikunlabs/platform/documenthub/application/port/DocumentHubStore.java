package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 문서 허브 저장소. 문서, 카테고리, 사용량이 한 거래로 묶이므로 포트를 하나로 둔다.
 *
 * <p>모든 구현이 지킬 것({@code DocumentHubStoreContractTest}가 확인한다):
 * <ul>
 *   <li>모든 동작은 넘겨받은 계정 안에서만 일어난다. 다른 계정의 자원은 없는 자원과 똑같이 다룬다.</li>
 *   <li>쓰기 하나는 전부 반영되거나 전혀 반영되지 않는다. 확인과 갱신 사이에 다른 쓰기가 끼어들 수 없다.</li>
 *   <li>읽기는 이미 끝난 쓰기를 항상 본다.</li>
 *   <li>실패는 {@code DocumentHubException}의 코드로 알린다. 여러 조건이 함께 실패하면 각 메서드에 적힌 순서에서
 *       앞선 코드를 쓴다.</li>
 *   <li>결과를 확정하지 못했으면 성공으로 돌려주지 않고 {@code TEMPORARILY_UNAVAILABLE}을 낸다.</li>
 *   <li>같은 계정의 쓰기가 몰려 처리하지 못했을 때도 {@code TEMPORARILY_UNAVAILABLE}을 낼 수 있다. 이때 쓰기가 반영됐는지는
 *       알 수 없다. 생성은 같은 키로, 수정과 삭제는 같은 버전으로 다시 보내면 두 번 반영되지 않는다.</li>
 * </ul>
 */
public interface DocumentHubStore {

    /**
     * 쓰기 중단이면 {@code WRITES_PAUSED}로 거부한다(계약 §4.7, §12.1). 글을 읽어 판단하는 쓰기(고치기, 지우기)는
     * 읽기 결과를 보기 전에 이것을 먼저 부른다. 기본은 아무 일도 하지 않는다. 쓰기 중단 감싸개만 거부한다.
     */
    default void requireWritesOpen(AccountId accountId) {
    }

    /** 순서는 정하지 않는다. */
    List<Category> findCategories(AccountId accountId);

    /** 본문 없이 문서 정보만 모두 읽는다. 순서는 정하지 않는다. */
    List<Document> findDocuments(AccountId accountId);

    /** 문서 정보와 본문은 항상 같은 판이어야 한다. */
    Optional<DocumentWithContent> findDocument(AccountId accountId, DocumentId documentId);

    /** 저장한 적이 없는 계정이면 {@link StorageUsage#EMPTY}. */
    StorageUsage findUsage(AccountId accountId);

    /**
     * 순서: 같은 키의 앞선 결과(내용이 다르면 IDEMPOTENCY_KEY_REUSED, 만든 자원이 지워졌으면 CATEGORY_NOT_FOUND)
     * → DOCUMENT_HUB_CLOSED → CATEGORY_LIMIT_REACHED → CATEGORY_NAME_CONFLICT → {@link DuplicateIdException}.
     */
    Created<Category> createCategory(CreateCategoryCommand command);

    /**
     * 순서: DOCUMENT_HUB_CLOSED → CATEGORY_NOT_FOUND → VERSION_CONFLICT → CATEGORY_NAME_CONFLICT.
     * 대소문자만 바꾸는 것처럼 비교용 이름이 자기 자신과 같으면 충돌이 아니다.
     */
    Category renameCategory(RenameCategoryCommand command);

    /** 순서: DOCUMENT_HUB_CLOSED → CATEGORY_NOT_FOUND → CATEGORY_NOT_EMPTY → VERSION_CONFLICT. */
    void deleteCategory(AccountId accountId, CategoryId categoryId, int expectedVersion);

    /**
     * 순서: 같은 키의 앞선 결과(내용이 다르면 IDEMPOTENCY_KEY_REUSED, 만든 자원이 지워졌으면 DOCUMENT_NOT_FOUND)
     * → DOCUMENT_HUB_CLOSED → 최근 같은 내용의 문서(있으면 그 문서를 돌려주고 새 키도 그 문서에 묶는다)
     * → DOCUMENT_LIMIT_REACHED → STORAGE_QUOTA_EXCEEDED → CATEGORY_NOT_FOUND → {@link DuplicateIdException}.
     *
     * <p>최근 같은 내용의 문서는 만든 그대로(버전 1)일 때만 중복이다. 그 뒤 수정하거나 옮기거나 지웠으면 보낸 내용이 남아 있지
     * 않을 수 있으므로 새 문서를 만들고, 이후의 중복은 새 문서로 판단한다. 새 키를 기존 문서에 묶는 순간에도 버전 1이어야 한다.
     * 같은 키를 다시 보낸 것은 앞선 요청의 재전송이므로, 그 문서가 수정됐어도 지금의 문서를 돌려준다.
     */
    Created<Document> createDocument(CreateDocumentCommand command);

    /**
     * 웹 기본 문서함 생략 요청의 앞선 결과를 찾는다. 같은 키가 없으면 비어 있다. 기본 문서함을 찾거나 만들기 전에 부른다.
     * 쓰기 경로의 재전송 확인이므로 쓰기 중단 중에는 거부된다.
     *
     * <p>순서: 지문이 다르면 IDEMPOTENCY_KEY_REUSED → 만든 문서가 지워졌으면 DOCUMENT_NOT_FOUND. 카테고리 상태와 무관하다.
     */
    Optional<Created<Document>> replayDocument(AccountId accountId, DuplicateGuard guard, Instant now);

    /**
     * 이용자 키 없이 기본 문서함 카테고리를 만든다. 멱등 기록을 남기지 않는다.
     * 순서: DOCUMENT_HUB_CLOSED → CATEGORY_LIMIT_REACHED → CATEGORY_NAME_CONFLICT.
     */
    void createDefaultCategory(AccountId accountId, Category category, DocumentHubLimits limits);

    /**
     * 순서: DOCUMENT_HUB_CLOSED → DOCUMENT_NOT_FOUND → STORAGE_QUOTA_EXCEEDED(늘어날 때만) → VERSION_CONFLICT
     * → CATEGORY_NOT_FOUND.
     */
    Document updateDocument(UpdateDocumentCommand command);

    /**
     * 순서: DOCUMENT_HUB_CLOSED → DOCUMENT_NOT_FOUND → VERSION_CONFLICT.
     *
     * <p>성공하면 같은 거래에서 지움 표시를 남긴다(계약 §10.1). 표시에는 문서 번호와 {@code deletedAt}만 들어간다.
     * 거래가 실패하면 표시도 남지 않는다.
     *
     * @param deletedAt 서버가 정한 지운 시각. 호출하는 쪽이 정한다.
     */
    void deleteDocument(AccountId accountId, DocumentId documentId, int expectedVersion, Instant deletedAt);
}
