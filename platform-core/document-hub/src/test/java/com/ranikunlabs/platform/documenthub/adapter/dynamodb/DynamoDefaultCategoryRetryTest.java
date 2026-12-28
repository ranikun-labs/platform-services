package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

/**
 * 기본 문서함 카테고리 생성의 재시도 경로를 DynamoDB 호출 수준에서 시험한다. 가짜 클라이언트가 조건 실패를 일으키고,
 * 실제 저장소 코드가 사용량을 다시 읽어 판단하는 순서를 확인한다. 로컬 DynamoDB 없이 돈다.
 */
class DynamoDefaultCategoryRetryTest {

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final List<TransactWriteItemsRequest> sent = new ArrayList<>();

    /**
     * usages: 읽기마다 차례로 돌려줄 사용량(마지막 값이 반복된다). cancels: 앞의 몇 번 거래를 첫 항목 조건 실패로 막는다.
     */
    private void createDefaultCategory(int cancels, StorageUsage... usages) {
        int[] reads = {0};
        DynamoDbClient client = (DynamoDbClient) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return method.getName().equals("hashCode") ? 0 : null;
                    }
                    if (method.getName().equals("getItem")) {
                        assertThat(((GetItemRequest) args[0]).consistentRead()).isTrue();
                        StorageUsage usage = usages[Math.min(reads[0]++, usages.length - 1)];
                        return GetItemResponse.builder().item(DocumentHubItems.usage(account, usage)).build();
                    }
                    if (method.getName().equals("transactWriteItems")) {
                        sent.add((TransactWriteItemsRequest) args[0]);
                        if (sent.size() <= cancels) {
                            throw TransactionCanceledException.builder().cancellationReasons(
                                    CancellationReason.builder().code("ConditionalCheckFailed").build(),
                                    CancellationReason.builder().code("None").build(),
                                    CancellationReason.builder().code("None").build()).build();
                        }
                        return TransactWriteItemsResponse.builder().build();
                    }
                    throw new AssertionError("unexpected DynamoDB call: " + method.getName());
                });
        new DynamoDocumentHubStore(client, "test-document-hub").createDefaultCategory(account,
                Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName("내 문서"),
                        Instant.parse("2026-01-01T00:00:00Z")),
                DocumentHubLimits.APPROVED_CEILING);
    }

    private static StorageUsage usage(int categories, boolean closed) {
        return new StorageUsage(0, 0, categories, closed);
    }

    private void assertRefused(DocumentHubErrorCode code, int cancels, StorageUsage... usages) {
        assertThatThrownBy(() -> createDefaultCategory(cancels, usages))
                .isInstanceOfSatisfying(DocumentHubException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void aFreedSlotOnTheRetryCommitsTheSameTransactionWithANewToken() {
        createDefaultCategory(1, usage(29, false), usage(29, false));

        assertThat(sent).hasSize(2);
        assertThat(sent.get(0).clientRequestToken()).isNotEqualTo(sent.get(1).clientRequestToken());
        assertThat(sent.get(1).transactItems()).isEqualTo(sent.get(0).transactItems());
    }

    @Test
    void aStillFullAccountRefusesWithTheLimitAfterOneAttempt() {
        assertRefused(DocumentHubErrorCode.CATEGORY_LIMIT_REACHED, 9, usage(29, false), usage(30, false));

        assertThat(sent).hasSize(1);
    }

    @Test
    void aClosedAccountWinsOverTheFullLimitAndStopsAfterOneAttempt() {
        assertRefused(DocumentHubErrorCode.DOCUMENT_HUB_CLOSED, 9, usage(29, false), usage(30, true));

        assertThat(sent).hasSize(1);
    }

    @Test
    void persistentConflictsEndAfterThreeAttemptsAsTemporarilyUnavailable() {
        assertRefused(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE, 9, usage(29, false));

        assertThat(sent).hasSize(3);
    }
}
