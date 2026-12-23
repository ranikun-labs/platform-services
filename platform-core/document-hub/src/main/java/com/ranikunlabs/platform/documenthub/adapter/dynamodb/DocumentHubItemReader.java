package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.BodyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CategoryRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.ContentFingerprintRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.DocumentRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.IdempotencyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.Operation;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 문서 허브 표의 읽기. 저장 포트의 읽기 네 가지와, 쓰기 전에 판정할 항목을 하나씩 읽는 메서드가 있다.
 *
 * <p>모두 강한 일관 읽기이고 계정 하나의 파티션만 읽는다. 끝까지 읽지 못했거나 항목이 손상됐으면 일부만 돌려주지 않고
 * {@code TEMPORARILY_UNAVAILABLE}을 낸다. 로그에는 고정 코드와 속성 이름만 남긴다.
 */
final class DocumentHubItemReader {

    private static final Logger log = LoggerFactory.getLogger(DocumentHubItemReader.class);

    private static final int BATCH_ATTEMPTS = 3;
    private static final long BATCH_RETRY_MILLIS = 50;

    private final DynamoDbClient client;
    private final String tableName;
    private final Integer pageSize;

    DocumentHubItemReader(DynamoDbClient client, String tableName) {
        this(client, tableName, null);
    }

    /** @param pageSize 한 번에 읽을 항목 수. 이어 읽기를 시험할 때만 쓴다. {@code null}이면 1MB까지 읽는다. */
    DocumentHubItemReader(DynamoDbClient client, String tableName, Integer pageSize) {
        this.client = Objects.requireNonNull(client, "client");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.pageSize = pageSize;
    }

    List<Category> findCategories(AccountId accountId) {
        return guarded(() -> queryAll(accountId, DocumentHubItems.CATEGORY_PREFIX,
                item -> DocumentHubItems.toCategory(item).category()));
    }

    /** 본문 항목은 읽지 않는다. */
    List<Document> findDocuments(AccountId accountId) {
        return guarded(() -> queryAll(accountId, DocumentHubItems.DOCUMENT_PREFIX,
                item -> DocumentHubItems.toDocument(item).document()));
    }

    StorageUsage findUsage(AccountId accountId) {
        return findStoredUsage(accountId).orElse(StorageUsage.EMPTY);
    }

    /** 저장한 적이 없는 계정이면 비어 있다. */
    Optional<StorageUsage> findStoredUsage(AccountId accountId) {
        return get(DocumentHubItems.usageKey(accountId), DocumentHubItems::toUsage);
    }

    Optional<CategoryRow> findCategoryRow(AccountId accountId, CategoryId categoryId) {
        return get(DocumentHubItems.categoryKey(accountId, categoryId), DocumentHubItems::toCategory);
    }

    /** 본문이 없는 깨진 문서도 돌려준다. 삭제할 수 있어야 하기 때문이다. */
    Optional<DocumentRow> findDocumentRow(AccountId accountId, DocumentId documentId) {
        return get(DocumentHubItems.documentKey(accountId, documentId), DocumentHubItems::toDocument);
    }

    Optional<IdempotencyRow> findIdempotency(AccountId accountId, Operation operation, String keyHash) {
        return get(DocumentHubItems.idempotencyKey(accountId, operation, keyHash), DocumentHubItems::toIdempotency);
    }

    Optional<ContentFingerprintRow> findContentFingerprint(AccountId accountId, String fingerprint) {
        return get(DocumentHubItems.contentFingerprintKey(accountId, fingerprint),
                DocumentHubItems::toContentFingerprint);
    }

    private <T> Optional<T> get(Map<String, AttributeValue> key, Function<Map<String, AttributeValue>, T> mapper) {
        return guarded(() -> {
            GetItemResponse response = client.getItem(GetItemRequest.builder().tableName(tableName)
                    .key(key).consistentRead(true).build());
            return response.hasItem() ? Optional.of(mapper.apply(response.item())) : Optional.empty();
        });
    }

    /**
     * 문서 정보와 본문을 함께 읽는다. 두 항목이 같은 순간의 값이라는 보장이 없으므로 짝이 맞는지 확인하고, 어긋나면 둘 다
     * 한 번만 다시 읽는다. 문서 정보가 없으면 본문이 남아 있어도 없는 문서다.
     */
    Optional<DocumentWithContent> findDocument(AccountId accountId, DocumentId documentId) {
        return guarded(() -> {
            Pair pair = readPair(accountId, documentId);
            if (pair.isTorn()) {
                pair = readPair(accountId, documentId);
            }
            if (pair.document() == null) {
                return Optional.empty();
            }
            if (pair.isTorn()) {
                log.error(pair.body() == null ? "DOCUMENT_HUB_BODY_MISSING" : "DOCUMENT_HUB_BODY_VERSION_MISMATCH");
                throw unavailable();
            }
            return Optional.of(new DocumentWithContent(pair.document().document(), pair.body().content()));
        });
    }

    private record Pair(DocumentRow document, BodyRow body) {

        /** 문서는 있는데 짝이 되는 본문이 없다. 제목만 바뀐 문서는 {@code version}이 달라도 짝이 맞는다. */
        boolean isTorn() {
            return document != null && (body == null || document.contentVersion() != body.version());
        }
    }

    private Pair readPair(AccountId accountId, DocumentId documentId) {
        Map<String, AttributeValue> documentKey = DocumentHubItems.documentKey(accountId, documentId);
        Map<String, AttributeValue> bodyKey = DocumentHubItems.bodyKey(accountId, documentId);
        List<Map<String, AttributeValue>> items = batchGet(List.of(documentKey, bodyKey));
        DocumentRow document = find(items, documentKey).map(DocumentHubItems::toDocument).orElse(null);
        if (document == null) {
            return new Pair(null, null);
        }
        return new Pair(document, find(items, bodyKey).map(DocumentHubItems::toBody).orElse(null));
    }

    private static Optional<Map<String, AttributeValue>> find(List<Map<String, AttributeValue>> items,
                                                              Map<String, AttributeValue> key) {
        return items.stream().filter(item -> item.entrySet().containsAll(key.entrySet())).findFirst();
    }

    /** 처리되지 않은 키는 다시 요청한다. 끝내 읽지 못한 항목을 없는 항목으로 다루지 않는다. */
    private List<Map<String, AttributeValue>> batchGet(List<Map<String, AttributeValue>> keys) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, KeysAndAttributes> pending = Map.of(tableName,
                KeysAndAttributes.builder().keys(keys).consistentRead(true).build());
        for (int attempt = 1; ; attempt++) {
            BatchGetItemResponse response = client.batchGetItem(
                    BatchGetItemRequest.builder().requestItems(pending).build());
            items.addAll(response.responses().getOrDefault(tableName, List.of()));
            pending = response.unprocessedKeys();
            if (pending.isEmpty()) {
                return items;
            }
            if (attempt == BATCH_ATTEMPTS) {
                log.warn("DOCUMENT_HUB_READ_INCOMPLETE");
                throw unavailable();
            }
            pause(attempt * BATCH_RETRY_MILLIS);
        }
    }

    /** 한 번의 응답은 1MB에서 끊긴다. 이어 읽을 위치가 없어질 때까지 읽는다. */
    private <T> List<T> queryAll(AccountId accountId, String sortKeyPrefix,
                                 Function<Map<String, AttributeValue>, T> mapper) {
        List<T> results = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryResponse page = client.query(QueryRequest.builder().tableName(tableName)
                    .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                    .expressionAttributeNames(Map.of("#pk", DocumentHubItems.PK, "#sk", DocumentHubItems.SK))
                    .expressionAttributeValues(Map.of(":pk", DocumentHubItems.partition(accountId),
                            ":prefix", AttributeValue.fromS(sortKeyPrefix)))
                    .consistentRead(true).limit(pageSize).exclusiveStartKey(startKey).build());
            page.items().forEach(item -> results.add(mapper.apply(item)));
            startKey = page.lastEvaluatedKey();
        } while (!startKey.isEmpty());
        return List.copyOf(results);
    }

    private static <T> T guarded(Supplier<T> read) {
        try {
            return read.get();
        } catch (CorruptItemException exception) {
            log.error("DOCUMENT_HUB_ITEM_CORRUPT {}", exception.getMessage());
        } catch (SdkException exception) {
            // 예외 메시지에는 요청 내용이 섞일 수 있어 종류만 남긴다.
            log.warn("DOCUMENT_HUB_READ_FAILED {}", exception.getClass().getSimpleName());
        }
        throw unavailable();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static DocumentHubException unavailable() {
        return new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
    }
}
