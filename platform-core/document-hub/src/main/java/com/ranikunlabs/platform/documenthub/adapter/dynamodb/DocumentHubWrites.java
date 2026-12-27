package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.BodyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CategoryRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.ContentFingerprintRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.DocumentRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.IdempotencyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.Operation;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateGuard;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CATEGORY_COUNT;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CATEGORY_ID;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CONTENT_VERSION;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.DOCUMENT_COUNT;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.EXPIRES_AT;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.LIMIT_BYTES;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.NAME;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.NAME_HASH;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.PK;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.RESULT_ID;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.SIZE_BYTES;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.STATUS;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.STATUS_OPEN;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.TITLE;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.TITLE_NORM;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.UPDATED_AT;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.USED_BYTES;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.VERSION;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.millis;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.n;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.s;

/**
 * 계정 하나의 거래에 넣을 항목을 만든다. 항목마다 조건과 갱신이 한 요청에 들어가므로 확인과 쓰기 사이에 다른 쓰기가 끼어들 수 없다.
 * 어떤 항목을 어떤 순서로 묶을지는 {@link DynamoDocumentHubStore}가 정한다.
 */
record DocumentHubWrites(String table, AccountId accountId) {

    // ---- 사용량 ----

    TransactWriteItem usageIsOpen() {
        Expression e = new Expression();
        return check(DocumentHubItems.usageKey(accountId), e, e.isOpen());
    }

    /** @param usage 방금 읽은 사용량. 한도가 그 사이 바뀌었으면 거래가 실패한다. */
    TransactWriteItem usageAddsDocument(StorageUsage usage, long sizeBytes, DocumentHubLimits limits) {
        Expression e = new Expression();
        return update(DocumentHubItems.usageKey(accountId), e,
                "SET " + e.add(USED_BYTES, sizeBytes) + ", " + e.add(DOCUMENT_COUNT, 1),
                e.isOpen() + " AND " + e.compare(DOCUMENT_COUNT, "<", limits.maxDocuments())
                        + " AND " + e.hasRoomFor(usage, sizeBytes, limits));
    }

    /** 늘어날 때만 한도를 본다. 줄어들 때는 사용량이 음수가 되지 않는지만 본다. */
    TransactWriteItem usageResizes(StorageUsage usage, long delta, DocumentHubLimits limits) {
        if (delta == 0) {
            return usageIsOpen();
        }
        Expression e = new Expression();
        return update(DocumentHubItems.usageKey(accountId), e, "SET " + e.add(USED_BYTES, delta),
                e.isOpen() + " AND " + (delta > 0 ? e.hasRoomFor(usage, delta, limits)
                        : e.compare(USED_BYTES, ">=", -delta)));
    }

    TransactWriteItem usageRemovesDocument(long sizeBytes) {
        Expression e = new Expression();
        return update(DocumentHubItems.usageKey(accountId), e,
                "SET " + e.add(USED_BYTES, -sizeBytes) + ", " + e.add(DOCUMENT_COUNT, -1),
                e.isOpen() + " AND " + e.compare(USED_BYTES, ">=", sizeBytes)
                        + " AND " + e.compare(DOCUMENT_COUNT, ">", 0));
    }

    TransactWriteItem usageAddsCategory(DocumentHubLimits limits) {
        Expression e = new Expression();
        return update(DocumentHubItems.usageKey(accountId), e, "SET " + e.add(CATEGORY_COUNT, 1),
                e.isOpen() + " AND " + e.compare(CATEGORY_COUNT, "<", limits.maxCategories()));
    }

    TransactWriteItem usageRemovesCategory() {
        Expression e = new Expression();
        return update(DocumentHubItems.usageKey(accountId), e, "SET " + e.add(CATEGORY_COUNT, -1),
                e.isOpen() + " AND " + e.compare(CATEGORY_COUNT, ">", 0));
    }

    // ---- 카테고리 ----

    TransactWriteItem categoryIsCreated(CategoryRow row) {
        return putNew(DocumentHubItems.category(accountId, row));
    }

    /** 문서 수는 건드리지 않는다. 읽은 뒤 문서가 늘었을 수 있다. */
    TransactWriteItem categoryIsRenamed(Category renamed, String nameHash, int expectedVersion) {
        Expression e = new Expression();
        return update(DocumentHubItems.categoryKey(accountId, renamed.id()), e,
                "SET " + String.join(", ", e.set(NAME, s(renamed.name().value())), e.set(NAME_HASH, s(nameHash)),
                        e.set(VERSION, n(renamed.version())), e.set(UPDATED_AT, millis(renamed.updatedAt()))),
                e.compare(VERSION, "=", expectedVersion));
    }

    TransactWriteItem emptyCategoryIsDeleted(CategoryId categoryId, int expectedVersion) {
        Expression e = new Expression();
        return delete(DocumentHubItems.categoryKey(accountId, categoryId), e,
                e.compare(DOCUMENT_COUNT, "=", 0) + " AND " + e.compare(VERSION, "=", expectedVersion));
    }

    TransactWriteItem categoryGainsDocument(CategoryId categoryId) {
        Expression e = new Expression();
        return update(DocumentHubItems.categoryKey(accountId, categoryId), e,
                "SET " + e.add(DOCUMENT_COUNT, 1), e.exists());
    }

    TransactWriteItem categoryLosesDocument(CategoryId categoryId) {
        Expression e = new Expression();
        return update(DocumentHubItems.categoryKey(accountId, categoryId), e,
                "SET " + e.add(DOCUMENT_COUNT, -1), e.compare(DOCUMENT_COUNT, ">", 0));
    }

    TransactWriteItem nameIsTaken(String nameHash, CategoryId categoryId) {
        return putNew(DocumentHubItems.categoryName(accountId, nameHash, categoryId));
    }

    TransactWriteItem nameIsReleased(String nameHash, CategoryId categoryId) {
        Expression e = new Expression();
        return delete(DocumentHubItems.categoryNameKey(accountId, nameHash), e,
                e.compare(CATEGORY_ID, "=", s(categoryId.value().toString())));
    }

    // ---- 문서 ----

    TransactWriteItem documentIsCreated(Document document) {
        return putNew(DocumentHubItems.document(accountId, new DocumentRow(document, document.version())));
    }

    TransactWriteItem bodyIsCreated(DocumentId documentId, BodyRow row) {
        return putNew(DocumentHubItems.body(accountId, documentId, row));
    }

    /** @param contentVersion 본문도 함께 쓰면 새 버전, 아니면 읽은 값 그대로. */
    TransactWriteItem documentIsRevised(Document revised, int contentVersion, int expectedVersion) {
        Expression e = new Expression();
        return update(DocumentHubItems.documentKey(accountId, revised.id()), e,
                "SET " + String.join(", ", e.set(TITLE, s(revised.title().value())),
                        e.set(TITLE_NORM, s(revised.title().normalized())),
                        e.set(CATEGORY_ID, s(revised.categoryId().value().toString())),
                        e.set(SIZE_BYTES, n(revised.sizeBytes())), e.set(VERSION, n(revised.version())),
                        e.set(CONTENT_VERSION, n(contentVersion)), e.set(UPDATED_AT, millis(revised.updatedAt()))),
                e.compare(VERSION, "=", expectedVersion));
    }

    /** 같은 거래의 문서 버전 조건이 지키므로 본문에는 조건을 걸지 않는다. */
    TransactWriteItem bodyIsReplaced(DocumentId documentId, BodyRow row) {
        return TransactWriteItem.builder()
                .put(put -> put.tableName(table).item(DocumentHubItems.body(accountId, documentId, row))).build();
    }

    TransactWriteItem documentIsDeleted(DocumentId documentId, int expectedVersion) {
        Expression e = new Expression();
        return delete(DocumentHubItems.documentKey(accountId, documentId), e,
                e.compare(VERSION, "=", expectedVersion));
    }

    /**
     * 지움 표시는 조건 없이 쓴다. 같은 번호의 표시가 남아 있어도(복구 과정의 잔여 등) 삭제가 막히지 않게 한다.
     * 문서 정보의 버전 조건이 문서당 삭제 한 번만 통과시키므로 이 항목이 처음 시각을 덮어쓰는 일은 없다.
     */
    TransactWriteItem deletionMarkerIsWritten(DocumentId documentId, Instant deletedAt) {
        return TransactWriteItem.builder()
                .put(put -> put.tableName(table).item(DocumentHubItems.deletionMarker(accountId, documentId, deletedAt)))
                .build();
    }

    /** 본문이 이미 없는 깨진 문서도 지울 수 있게 조건을 걸지 않는다. */
    TransactWriteItem bodyIsDeleted(DocumentId documentId) {
        return TransactWriteItem.builder()
                .delete(delete -> delete.tableName(table).key(DocumentHubItems.bodyKey(accountId, documentId))).build();
    }

    TransactWriteItem documentIsUntouched(DocumentId documentId) {
        Expression e = new Expression();
        return check(DocumentHubItems.documentKey(accountId, documentId), e, e.compare(VERSION, "=", 1));
    }

    // ---- 중복 생성 방지 ----

    TransactWriteItem keyIsUsed(Operation operation, DuplicateGuard guard, UUID resultId, Instant now) {
        Expression e = new Expression();
        return put(DocumentHubItems.idempotency(accountId, operation, guard.keyHash(),
                        new IdempotencyRow(guard.fingerprint(), resultId, guard.expiresAt())), e,
                e.isAbsentOrExpired(now));
    }

    /** @param outdated 지금 기록이 가리키지만 더는 같은 내용이 아닌 문서. 이 문서를 가리키는 기록만 덮어쓸 수 있다. */
    TransactWriteItem contentIsRemembered(String fingerprint, ContentFingerprintRow row,
                                          Optional<DocumentId> outdated, Instant now) {
        Expression e = new Expression();
        String condition = e.isAbsentOrExpired(now);
        if (outdated.isPresent()) {
            condition += " OR " + e.compare(RESULT_ID, "=", s(outdated.get().value().toString()));
        }
        return put(DocumentHubItems.contentFingerprint(accountId, fingerprint, row), e, condition);
    }

    // ---- 식 ----

    /** 식에 쓴 이름과 값만 모은다. 속성 이름은 모두 별칭으로 써서 예약어와 겹치지 않는다. */
    private static final class Expression {

        private final Map<String, String> names = new HashMap<>();
        private final Map<String, AttributeValue> values = new HashMap<>();

        private String name(String attribute) {
            names.put("#" + attribute, attribute);
            return "#" + attribute;
        }

        private String value(AttributeValue value) {
            String placeholder = ":v" + values.size();
            values.put(placeholder, value);
            return placeholder;
        }

        String set(String attribute, AttributeValue value) {
            return name(attribute) + " = " + value(value);
        }

        /** 속성이 없으면 실패한다. 없는 값을 0으로 보고 더하지 않는다. */
        String add(String attribute, long delta) {
            return name(attribute) + " = " + name(attribute) + " + " + value(n(delta));
        }

        String compare(String attribute, String operator, long value) {
            return compare(attribute, operator, n(value));
        }

        /** 항목이나 속성이 없으면 거짓이다. */
        String compare(String attribute, String operator, AttributeValue value) {
            return name(attribute) + " " + operator + " " + value(value);
        }

        String isOpen() {
            return compare(STATUS, "=", s(STATUS_OPEN));
        }

        String exists() {
            return "attribute_exists(" + name(PK) + ")";
        }

        String isAbsent() {
            return "attribute_not_exists(" + name(PK) + ")";
        }

        String isAbsentOrExpired(Instant now) {
            return isAbsent() + " OR " + compare(EXPIRES_AT, "<=", millis(now));
        }

        String hasRoomFor(StorageUsage usage, long addedBytes, DocumentHubLimits limits) {
            String sameLimit = usage.ownLimitBytes().isPresent()
                    ? compare(LIMIT_BYTES, "=", usage.ownLimitBytes().getAsLong())
                    : "attribute_not_exists(" + name(LIMIT_BYTES) + ")";
            return compare(USED_BYTES, "<=", usage.maxBytes(limits) - addedBytes) + " AND " + sameLimit;
        }
    }

    private TransactWriteItem putNew(Map<String, AttributeValue> item) {
        Expression e = new Expression();
        return put(item, e, e.isAbsent());
    }

    private TransactWriteItem put(Map<String, AttributeValue> item, Expression e, String condition) {
        return DynamoTransactions.put(table, item, condition, e.names, e.values);
    }

    private TransactWriteItem update(Map<String, AttributeValue> key, Expression e, String update, String condition) {
        return DynamoTransactions.update(table, key, update, condition, e.names, e.values);
    }

    private TransactWriteItem check(Map<String, AttributeValue> key, Expression e, String condition) {
        return DynamoTransactions.check(table, key, condition, e.names, e.values);
    }

    /** 공통 모듈에는 삭제 항목을 만드는 메서드가 없어 같은 검사를 거쳐 직접 만든다. */
    private TransactWriteItem delete(Map<String, AttributeValue> key, Expression e, String condition) {
        DynamoTransactions.requireMatchingPlaceholders(e.names, e.values, condition);
        return TransactWriteItem.builder().delete(delete -> delete.tableName(table).key(key)
                .conditionExpression(condition).expressionAttributeNames(e.names)
                .expressionAttributeValues(e.values)).build();
    }
}
