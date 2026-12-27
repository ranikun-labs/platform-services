package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits.Period;
import com.ranikunlabs.platform.documenthub.domain.Sha256;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import com.ranikunlabs.platform.documenthub.domain.TitleNormalizer;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Duration;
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

    // 속성 이름. 갱신식과 조건식도 글자를 다시 적지 않고 이 이름을 쓴다.
    static final String TYPE = "type";
    static final String SCHEMA_VERSION = "schemaVersion";
    static final String USED_BYTES = "usedBytes";
    static final String LIMIT_BYTES = "limitBytes";
    static final String DOCUMENT_COUNT = "documentCount";
    static final String CATEGORY_COUNT = "categoryCount";
    static final String STATUS = "status";
    static final String NAME = "name";
    static final String NAME_HASH = "nameHash";
    static final String TITLE = "title";
    static final String TITLE_NORM = "titleNorm";
    static final String CATEGORY_ID = "categoryId";
    static final String SIZE_BYTES = "sizeBytes";
    static final String VERSION = "version";
    static final String CONTENT_VERSION = "contentVersion";
    static final String SOURCE = "source";
    static final String CREATED_AT = "createdAt";
    static final String UPDATED_AT = "updatedAt";
    static final String CONTENT = "content";
    static final String FINGERPRINT = "fingerprint";
    static final String RESULT_ID = "resultId";
    static final String EXPIRES_AT = "expiresAt";
    static final String TTL = "ttl";
    static final String COUNT = "count";

    /** {@link #STATUS}의 값. */
    static final String STATUS_OPEN = "OPEN";
    static final String STATUS_CLOSED = "CLOSED";

    static final String CATEGORY_PREFIX = "CAT#";
    static final String DOCUMENT_PREFIX = "DOC#";
    /** 이용자가 지운 문서의 표시. 제목과 본문을 담지 않는다(계약 §3.3, §10.1). */
    static final String DELETED_PREFIX = "DEL#";
    static final String DELETED_AT = "deletedAt";

    private static final String BODY_PREFIX = "BODY#";
    static final int CURRENT_SCHEMA_VERSION = 1;

    /**
     * 지움 표시를 두는 기간. 백업 보존 35일보다 길어야 복원 때 표시를 읽을 수 있다(계약 §10.1, DH-13).
     * 값을 바꾸면 계약 §10.1과 복원 절차를 함께 고친다.
     */
    static final Duration DELETION_MARKER_RETENTION = Duration.ofDays(40);

    /** 구간이 끝난 뒤 요청 횟수를 더 두는 시간. 서버 시계가 조금 늦어도 세는 중에 지워지지 않게 한다. */
    private static final long REQUEST_COUNT_GRACE_SECONDS = 60;

    /** 항목의 {@code type} 값. 정렬 키의 앞부분과 같은 이름을 쓴다. */
    enum Type { USAGE, CAT, CATNAME, DOC, BODY, IDEM, MCP_FP, DEL, RL }

    /** 멱등 키가 묶이는 동작. 같은 키라도 동작이 다르면 다른 기록이다. */
    enum Operation {
        CATEGORY_CREATE("category.create"),
        DOCUMENT_CREATE("document.create");

        private final String key;

        Operation(String key) {
            this.key = key;
        }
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

    static Map<String, AttributeValue> deletionMarkerKey(AccountId accountId, DocumentId documentId) {
        return key(accountId, DELETED_PREFIX + documentId.value());
    }

    static Map<String, AttributeValue> idempotencyKey(AccountId accountId, Operation operation, String keyHash) {
        return key(accountId, "IDEM#" + operation.key + "#" + keyHash);
    }

    static Map<String, AttributeValue> contentFingerprintKey(AccountId accountId, String fingerprint) {
        return key(accountId, "IDEM#mcp-fp#" + fingerprint);
    }

    /** 계정 자료와 파티션을 나눈다. 요청이 몰려도 문서를 저장하는 파티션에 부담을 주지 않는다. */
    static Map<String, AttributeValue> requestCountKey(AccountId accountId, RequestKind kind, Period period,
                                                       long startsAt) {
        return Map.of(PK, s("RL#" + accountId.value() + "#" + kind.name()), SK, s(period.name() + "#" + startsAt));
    }

    static long requestCountTtl(long endsAt) {
        return endsAt + REQUEST_COUNT_GRACE_SECONDS;
    }

    static String nameHash(DisplayText name) {
        return Sha256.hexOf(name.normalized());
    }

    // ---- 도메인 → 항목 ----

    static Map<String, AttributeValue> usage(AccountId accountId, StorageUsage usage) {
        Map<String, AttributeValue> item = item(usageKey(accountId), Type.USAGE);
        item.put(USED_BYTES, n(usage.usedBytes()));
        item.put(DOCUMENT_COUNT, n(usage.documentCount()));
        item.put(CATEGORY_COUNT, n(usage.categoryCount()));
        item.put(STATUS, s(usage.closed() ? STATUS_CLOSED : STATUS_OPEN));
        usage.ownLimitBytes().ifPresent(limit -> item.put(LIMIT_BYTES, n(limit)));
        return item;
    }

    static Map<String, AttributeValue> category(AccountId accountId, CategoryRow row) {
        Category category = row.category();
        Map<String, AttributeValue> item = item(categoryKey(accountId, category.id()), Type.CAT);
        item.put(NAME, s(category.name().value()));
        item.put(NAME_HASH, s(row.nameHash()));
        item.put(DOCUMENT_COUNT, n(category.documentCount()));
        item.put(VERSION, n(category.version()));
        item.put(CREATED_AT, millis(category.createdAt()));
        item.put(UPDATED_AT, millis(category.updatedAt()));
        return item;
    }

    static Map<String, AttributeValue> categoryName(AccountId accountId, String nameHash, CategoryId categoryId) {
        Map<String, AttributeValue> item = item(categoryNameKey(accountId, nameHash), Type.CATNAME);
        item.put(CATEGORY_ID, s(categoryId.value().toString()));
        return item;
    }

    static Map<String, AttributeValue> document(AccountId accountId, DocumentRow row) {
        Document document = row.document();
        Map<String, AttributeValue> item = item(documentKey(accountId, document.id()), Type.DOC);
        item.put(TITLE, s(document.title().value()));
        item.put(TITLE_NORM, s(document.title().normalized()));
        item.put(CATEGORY_ID, s(document.categoryId().value().toString()));
        item.put(SIZE_BYTES, n(document.sizeBytes()));
        item.put(VERSION, n(document.version()));
        item.put(CONTENT_VERSION, n(row.contentVersion()));
        item.put(SOURCE, s(document.source().name()));
        item.put(CREATED_AT, millis(document.createdAt()));
        item.put(UPDATED_AT, millis(document.updatedAt()));
        return item;
    }

    /**
     * 지움 표시. 속성은 이 목록뿐이다. 지운 시각은 서버가 정한 시각을 그대로 쓰고, {@code ttl}은 그 시각에 보존 기간을
     * 더해 초로 올림한 값이다.
     */
    static Map<String, AttributeValue> deletionMarker(AccountId accountId, DocumentId documentId, Instant deletedAt) {
        Map<String, AttributeValue> item = item(deletionMarkerKey(accountId, documentId), Type.DEL);
        item.put(DELETED_AT, millis(deletedAt));
        item.put(TTL, n(Math.ceilDiv(deletedAt.plus(DELETION_MARKER_RETENTION).toEpochMilli(), 1000L)));
        return item;
    }

    static Map<String, AttributeValue> body(AccountId accountId, DocumentId documentId, BodyRow row) {
        Map<String, AttributeValue> item = item(bodyKey(accountId, documentId), Type.BODY);
        item.put(CONTENT, s(row.content()));
        item.put(VERSION, n(row.version()));
        return item;
    }

    static Map<String, AttributeValue> idempotency(AccountId accountId, Operation operation, String keyHash,
                                                   IdempotencyRow row) {
        Map<String, AttributeValue> item = item(idempotencyKey(accountId, operation, keyHash), Type.IDEM);
        item.put(FINGERPRINT, s(row.fingerprint()));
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

    static StorageUsage toUsage(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.USAGE);
        String status = attributes.text(STATUS);
        if (!status.equals(STATUS_OPEN) && !status.equals(STATUS_CLOSED)) {
            throw attributes.corrupt(STATUS);
        }
        return new StorageUsage(attributes.number(USED_BYTES, 0),
                attributes.integer(DOCUMENT_COUNT, 0), attributes.integer(CATEGORY_COUNT, 0),
                status.equals(STATUS_CLOSED), item.containsKey(LIMIT_BYTES)
                        ? OptionalLong.of(attributes.number(LIMIT_BYTES, 1)) : OptionalLong.empty());
    }

    static CategoryRow toCategory(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.CAT);
        // 비교용 이름은 저장하지 않는다. 이름 항목을 찾을 때는 이 값이 아니라 nameHash를 쓴다.
        String name = attributes.text(NAME);
        return new CategoryRow(new Category(new CategoryId(attributes.idAfter(CATEGORY_PREFIX)),
                new DisplayText(name, TitleNormalizer.normalize(name)),
                attributes.integer(DOCUMENT_COUNT, 0), attributes.integer(VERSION, 1),
                attributes.instant(CREATED_AT), attributes.instant(UPDATED_AT)), attributes.text(NAME_HASH));
    }

    static CategoryId toCategoryName(Map<String, AttributeValue> item) {
        return new CategoryId(attributes(item, Type.CATNAME).uuid(CATEGORY_ID));
    }

    static DocumentRow toDocument(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.DOC);
        // 검색은 저장할 때 만든 비교용 제목을 쓴다. 정규화 규칙이 바뀌어도 읽으면서 다시 계산하지 않는다.
        DisplayText title = new DisplayText(attributes.text(TITLE), attributes.text(TITLE_NORM));
        int version = attributes.integer(VERSION, 1);
        int contentVersion = attributes.integer(CONTENT_VERSION, 1);
        if (contentVersion > version) {
            throw attributes.corrupt(CONTENT_VERSION);
        }
        return new DocumentRow(new Document(new DocumentId(attributes.idAfter(DOCUMENT_PREFIX)), title,
                new CategoryId(attributes.uuid(CATEGORY_ID)), attributes.number(SIZE_BYTES, 0), version,
                source(attributes),
                attributes.instant(CREATED_AT), attributes.instant(UPDATED_AT)), contentVersion);
    }

    static BodyRow toBody(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.BODY);
        // 빈 문서도 있으므로 빈 글자를 허용한다. 속성이 없는 것과는 다르다.
        return new BodyRow(attributes.string(CONTENT), attributes.integer(VERSION, 1));
    }

    static IdempotencyRow toIdempotency(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.IDEM);
        return new IdempotencyRow(attributes.text(FINGERPRINT), attributes.uuid(RESULT_ID),
                attributes.instant(EXPIRES_AT));
    }

    static ContentFingerprintRow toContentFingerprint(Map<String, AttributeValue> item) {
        ItemAttributes attributes = attributes(item, Type.MCP_FP);
        return new ContentFingerprintRow(new DocumentId(attributes.uuid(RESULT_ID)),
                attributes.instant(EXPIRES_AT));
    }

    private static DocumentSource source(ItemAttributes attributes) {
        return switch (attributes.text(SOURCE)) {
            case "WEB" -> DocumentSource.WEB;
            case "MCP" -> DocumentSource.MCP;
            default -> throw attributes.corrupt(SOURCE);
        };
    }

    private static ItemAttributes attributes(Map<String, AttributeValue> item, Type type) {
        ItemAttributes attributes = new ItemAttributes(item, type);
        if (!attributes.text(TYPE).equals(type.name())) {
            throw attributes.corrupt(TYPE);
        }
        if (attributes.integer(SCHEMA_VERSION, 1) != CURRENT_SCHEMA_VERSION) {
            throw attributes.corrupt(SCHEMA_VERSION);
        }
        return attributes;
    }

    private static Map<String, AttributeValue> key(AccountId accountId, String sortKey) {
        return Map.of(PK, partition(accountId), SK, s(sortKey));
    }

    private static Map<String, AttributeValue> item(Map<String, AttributeValue> key, Type type) {
        Map<String, AttributeValue> item = new HashMap<>(key);
        item.put(TYPE, s(type.name()));
        item.put(SCHEMA_VERSION, n(CURRENT_SCHEMA_VERSION));
        return item;
    }

    private static void putResult(Map<String, AttributeValue> item, UUID resultId, Instant expiresAt) {
        item.put(RESULT_ID, s(resultId.toString()));
        item.put(EXPIRES_AT, millis(expiresAt));
        // 초로 올림한다. 내리면 아직 유효한 기록이 자동 삭제 대상이 된다.
        item.put(TTL, n(Math.ceilDiv(expiresAt.toEpochMilli(), 1000L)));
    }

    static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }

    static AttributeValue millis(Instant instant) {
        if (!instant.equals(instant.truncatedTo(ChronoUnit.MILLIS))) {
            throw new IllegalArgumentException("Stored times must have millisecond precision");
        }
        return n(instant.toEpochMilli());
    }
}
