package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.Sha256;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import com.ranikunlabs.platform.documenthub.domain.TitleNormalizer;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * 문서 허브 표의 저장 형식. 키, 속성 이름, 값의 모양을 여기 한 곳에서만 정한다.
 *
 * <p>시각은 epoch 밀리초 숫자다. {@code ttl}만 DynamoDB 규칙에 따라 epoch 초다.
 * 읽을 때 형식이 다르면 기본값으로 채우지 않고 {@link CorruptItemException}을 던진다.
 */
final class DocumentHubItems {

    static final String PK = "pk";
    static final String SK = "sk";
    static final String CATEGORY_PREFIX = "CAT#";
    static final String DOCUMENT_PREFIX = "DOC#";

    private static final String BODY_PREFIX = "BODY#";
    private static final int SCHEMA_VERSION = 1;

    /** 항목의 {@code type} 값. 정렬 키의 앞부분과 같은 이름을 쓴다. */
    enum Type { USAGE, CAT, CATNAME, DOC, BODY, IDEM, MCP_FP }

    /** 멱등 키가 묶이는 동작. 같은 키라도 동작이 다르면 다른 기록이다. */
    enum Operation {
        CATEGORY_CREATE("category.create"),
        DOCUMENT_CREATE("document.create");

        private final String key;

        Operation(String key) {
            this.key = key;
        }
    }

    /** @param limitBytes 이 계정에만 따로 정한 한도. 없으면 서버 설정값을 쓴다. */
    record UsageRow(StorageUsage usage, OptionalLong limitBytes) {
    }

    /** @param nameHash 지금 잡고 있는 이름 항목의 해시. 이름에서 다시 계산하지 않는다. */
    record CategoryRow(Category category, String nameHash) {
    }

    /** @param contentVersion 본문을 마지막으로 쓴 때의 문서 버전. */
    record DocumentRow(Document document, int contentVersion) {
    }

    /** @param version 짝이 되는 문서 정보의 {@code contentVersion}. */
    record BodyRow(String content, int version) {
        @Override
        public String toString() {
            return "BodyRow[version=" + version + "]";
        }
    }

    record IdempotencyRow(String fingerprint, UUID resultId, Instant expiresAt) {
    }

    record ContentFingerprintRow(DocumentId documentId, Instant expiresAt) {
    }

    private DocumentHubItems() {
    }

    // ---- 키 ----

    static AttributeValue partition(AccountId accountId) {
        return s("ACCT#" + accountId.value());
    }

    static Map<String, AttributeValue> usageKey(AccountId accountId) {
        return key(accountId, "USAGE");
    }

    static Map<String, AttributeValue> categoryKey(AccountId accountId, CategoryId categoryId) {
        return key(accountId, CATEGORY_PREFIX + categoryId.value());
    }

    static Map<String, AttributeValue> categoryNameKey(AccountId accountId, String nameHash) {
        return key(accountId, "CATNAME#" + nameHash);
    }

    static Map<String, AttributeValue> documentKey(AccountId accountId, DocumentId documentId) {
        return key(accountId, DOCUMENT_PREFIX + documentId.value());
    }

    static Map<String, AttributeValue> bodyKey(AccountId accountId, DocumentId documentId) {
        return key(accountId, BODY_PREFIX + documentId.value());
    }

    static Map<String, AttributeValue> idempotencyKey(AccountId accountId, Operation operation, String keyHash) {
        return key(accountId, "IDEM#" + operation.key + "#" + keyHash);
    }

    static Map<String, AttributeValue> contentFingerprintKey(AccountId accountId, String fingerprint) {
        return key(accountId, "IDEM#mcp-fp#" + fingerprint);
    }

    static String nameHash(DisplayText name) {
        return Sha256.hexOf(name.normalized());
    }

    // ---- 도메인 → 항목 ----

    static Map<String, AttributeValue> usage(AccountId accountId, UsageRow row) {
        Map<String, AttributeValue> item = item(usageKey(accountId), Type.USAGE);
        item.put("usedBytes", n(row.usage().usedBytes()));
        item.put("documentCount", n(row.usage().documentCount()));
        item.put("categoryCount", n(row.usage().categoryCount()));
        item.put("status", s(row.usage().closed() ? "CLOSED" : "OPEN"));
        row.limitBytes().ifPresent(limit -> item.put("limitBytes", n(limit)));
        return item;
    }

    static Map<String, AttributeValue> category(AccountId accountId, CategoryRow row) {
        Category category = row.category();
        Map<String, AttributeValue> item = item(categoryKey(accountId, category.id()), Type.CAT);
        item.put("name", s(category.name().value()));
        item.put("nameHash", s(row.nameHash()));
        item.put("documentCount", n(category.documentCount()));
        item.put("version", n(category.version()));
        item.put("createdAt", millis(category.createdAt()));
        item.put("updatedAt", millis(category.updatedAt()));
        return item;
    }

    static Map<String, AttributeValue> categoryName(AccountId accountId, String nameHash, CategoryId categoryId) {
        Map<String, AttributeValue> item = item(categoryNameKey(accountId, nameHash), Type.CATNAME);
        item.put("categoryId", s(categoryId.value().toString()));
        return item;
    }

    static Map<String, AttributeValue> document(AccountId accountId, DocumentRow row) {
        Document document = row.document();
        Map<String, AttributeValue> item = item(documentKey(accountId, document.id()), Type.DOC);
        item.put("title", s(document.title().value()));
        item.put("titleNorm", s(document.title().normalized()));
        item.put("categoryId", s(document.categoryId().value().toString()));
        item.put("sizeBytes", n(document.sizeBytes()));
        item.put("version", n(document.version()));
        item.put("contentVersion", n(row.contentVersion()));
        item.put("source", s(document.source().name()));
        item.put("createdAt", millis(document.createdAt()));
        item.put("updatedAt", millis(document.updatedAt()));
        return item;
    }

    static Map<String, AttributeValue> body(AccountId accountId, DocumentId documentId, BodyRow row) {
        Map<String, AttributeValue> item = item(bodyKey(accountId, documentId), Type.BODY);
        item.put("content", s(row.content()));
        item.put("version", n(row.version()));
        return item;
    }

    static Map<String, AttributeValue> idempotency(AccountId accountId, Operation operation, String keyHash,
                                                   IdempotencyRow row) {
        Map<String, AttributeValue> item = item(idempotencyKey(accountId, operation, keyHash), Type.IDEM);
        item.put("fingerprint", s(row.fingerprint()));
        putResult(item, row.resultId(), row.expiresAt());
        return item;
    }

    static Map<String, AttributeValue> contentFingerprint(AccountId accountId, String fingerprint,
                                                          ContentFingerprintRow row) {
        Map<String, AttributeValue> item = item(contentFingerprintKey(accountId, fingerprint), Type.MCP_FP);
        putResult(item, row.documentId().value(), row.expiresAt());
        return item;
    }

    // ---- 항목 → 도메인 ----

    static UsageRow toUsage(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.USAGE);
        String status = attributes.text("status");
        if (!status.equals("OPEN") && !status.equals("CLOSED")) {
            throw attributes.corrupt("status");
        }
        StorageUsage usage = new StorageUsage(attributes.number("usedBytes", 0),
                attributes.integer("documentCount", 0), attributes.integer("categoryCount", 0),
                status.equals("CLOSED"));
        return new UsageRow(usage, item.containsKey("limitBytes")
                ? OptionalLong.of(attributes.number("limitBytes", 0)) : OptionalLong.empty());
    }

    static CategoryRow toCategory(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.CAT);
        // 비교용 이름은 저장하지 않는다. 이름 항목을 찾을 때는 이 값이 아니라 nameHash를 쓴다.
        String name = attributes.text("name");
        return new CategoryRow(new Category(new CategoryId(attributes.idAfter(CATEGORY_PREFIX)),
                new DisplayText(name, TitleNormalizer.normalize(name)),
                attributes.integer("documentCount", 0), attributes.integer("version", 1),
                attributes.instant("createdAt"), attributes.instant("updatedAt")), attributes.text("nameHash"));
    }

    static CategoryId toCategoryName(Map<String, AttributeValue> item) {
        return new CategoryId(attributes(item, Type.CATNAME).uuid("categoryId"));
    }

    static DocumentRow toDocument(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.DOC);
        // 검색은 저장할 때 만든 비교용 제목을 쓴다. 정규화 규칙이 바뀌어도 읽으면서 다시 계산하지 않는다.
        DisplayText title = new DisplayText(attributes.text("title"), attributes.text("titleNorm"));
        int version = attributes.integer("version", 1);
        int contentVersion = attributes.integer("contentVersion", 1);
        if (contentVersion > version) {
            throw attributes.corrupt("contentVersion");
        }
        return new DocumentRow(new Document(new DocumentId(attributes.idAfter(DOCUMENT_PREFIX)), title,
                new CategoryId(attributes.uuid("categoryId")), attributes.number("sizeBytes", 0), version,
                source(attributes),
                attributes.instant("createdAt"), attributes.instant("updatedAt")), contentVersion);
    }

    static BodyRow toBody(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.BODY);
        // 빈 문서도 있으므로 빈 글자를 허용한다. 속성이 없는 것과는 다르다.
        return new BodyRow(attributes.string("content"), attributes.integer("version", 1));
    }

    static IdempotencyRow toIdempotency(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.IDEM);
        return new IdempotencyRow(attributes.text("fingerprint"), attributes.uuid("resultId"),
                attributes.instant("expiresAt"));
    }

    static ContentFingerprintRow toContentFingerprint(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.MCP_FP);
        return new ContentFingerprintRow(new DocumentId(attributes.uuid("resultId")),
                attributes.instant("expiresAt"));
    }

    private static DocumentSource source(ItemAttributes attributes) {
        return switch (attributes.text("source")) {
            case "WEB" -> DocumentSource.WEB;
            case "MCP" -> DocumentSource.MCP;
            default -> throw attributes.corrupt("source");
        };
    }

    private static ItemAttributes attributes(Map<String, AttributeValue> item, Type type) {
        ItemAttributes attributes = new ItemAttributes(item, type);
        if (!attributes.text("type").equals(type.name())) {
            throw attributes.corrupt("type");
        }
        if (attributes.integer("schemaVersion", 1) != SCHEMA_VERSION) {
            throw attributes.corrupt("schemaVersion");
        }
        return attributes;
    }

    private static Map<String, AttributeValue> key(AccountId accountId, String sortKey) {
        return Map.of(PK, partition(accountId), SK, s(sortKey));
    }

    private static Map<String, AttributeValue> item(Map<String, AttributeValue> key, Type type) {
        Map<String, AttributeValue> item = new HashMap<>(key);
        item.put("type", s(type.name()));
        item.put("schemaVersion", n(SCHEMA_VERSION));
        return item;
    }

    private static void putResult(Map<String, AttributeValue> item, UUID resultId, Instant expiresAt) {
        item.put("resultId", s(resultId.toString()));
        item.put("expiresAt", millis(expiresAt));
        // 초로 올림한다. 내리면 아직 유효한 기록이 자동 삭제 대상이 된다.
        item.put("ttl", n(Math.ceilDiv(expiresAt.toEpochMilli(), 1000L)));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }

    private static AttributeValue millis(Instant instant) {
        if (!instant.equals(instant.truncatedTo(ChronoUnit.MILLIS))) {
            throw new IllegalArgumentException("Stored times must have millisecond precision");
        }
        return n(instant.toEpochMilli());
    }
}
