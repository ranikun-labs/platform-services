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
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 저장 형식을 글자 그대로 고정한다. 여기가 깨지면 이미 저장된 항목을 읽지 못하는 변경이다. */
class DocumentHubItemsTest {

    private static final AccountId ACCOUNT = new AccountId(UUID.fromString("00000000-0000-4000-8000-00000000000a"));
    private static final String PK = "ACCT#00000000-0000-4000-8000-00000000000a";
    private static final String CATEGORY = "00000000-0000-4000-8000-0000000000c1";
    private static final String DOCUMENT = "00000000-0000-4000-8000-0000000000d1";
    private static final CategoryId CATEGORY_ID = new CategoryId(UUID.fromString(CATEGORY));
    private static final DocumentId DOCUMENT_ID = new DocumentId(UUID.fromString(DOCUMENT));
    private static final Instant CREATED = Instant.ofEpochMilli(1_700_000_000_001L);
    private static final Instant UPDATED = Instant.ofEpochMilli(1_700_000_000_002L);
    /** "work"의 저장용 해시. 계산 방법이 바뀌면 이미 잡힌 이름을 찾지 못한다. */
    private static final String WORK_HASH = "2fe1b9afc31c5db7c786d5e4ac897380d13473605b98d7d6ab6a487bbfc2ed79";

    private static final CategoryRow CATEGORY_ROW = new CategoryRow(
            new Category(CATEGORY_ID, DisplayText.categoryName("Work"), 3, 2, CREATED, UPDATED), WORK_HASH);
    private static final DocumentRow DOCUMENT_ROW = new DocumentRow(new Document(DOCUMENT_ID,
            DisplayText.documentTitle("My  Title"), CATEGORY_ID, 20, 5, DocumentSource.MCP, CREATED, UPDATED), 4);
    private static final StorageUsage USAGE = new StorageUsage(20, 1, 2, false);

    @Test
    void usage() {
        Map<String, AttributeValue> item = DocumentHubItems.usage(ACCOUNT, USAGE);
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("USAGE"), "type", s("USAGE"), "schemaVersion", n(1),
                "usedBytes", n(20), "documentCount", n(1), "categoryCount", n(2), "status", s("OPEN")));
        assertThat(DocumentHubItems.toUsage(item)).isEqualTo(USAGE);

        StorageUsage closedWithOwnLimit = new StorageUsage(0, 0, 0, true, OptionalLong.of(99));
        Map<String, AttributeValue> closed = DocumentHubItems.usage(ACCOUNT, closedWithOwnLimit);
        assertThat(closed).containsEntry("status", s("CLOSED")).containsEntry("limitBytes", n(99));
        assertThat(DocumentHubItems.toUsage(closed)).isEqualTo(closedWithOwnLimit);
    }

    @Test
    void category() {
        Map<String, AttributeValue> item = DocumentHubItems.category(ACCOUNT, CATEGORY_ROW);
        assertThat(item).isEqualTo(Map.ofEntries(Map.entry("pk", s(PK)), Map.entry("sk", s("CAT#" + CATEGORY)),
                Map.entry("type", s("CAT")), Map.entry("schemaVersion", n(1)), Map.entry("name", s("Work")),
                Map.entry("nameHash", s(WORK_HASH)), Map.entry("documentCount", n(3)), Map.entry("version", n(2)),
                Map.entry("createdAt", n(1_700_000_000_001L)), Map.entry("updatedAt", n(1_700_000_000_002L))));
        assertThat(DocumentHubItems.toCategory(item)).isEqualTo(CATEGORY_ROW);
    }

    @Test
    void categoryName() {
        String hash = DocumentHubItems.nameHash(DisplayText.categoryName(" WORK "));
        assertThat(hash).isEqualTo(WORK_HASH);
        Map<String, AttributeValue> item = DocumentHubItems.categoryName(ACCOUNT, hash, CATEGORY_ID);
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("CATNAME#" + WORK_HASH), "type", s("CATNAME"),
                "schemaVersion", n(1), "categoryId", s(CATEGORY)));
        assertThat(DocumentHubItems.toCategoryName(item)).isEqualTo(CATEGORY_ID);
    }

    @Test
    void document() {
        Map<String, AttributeValue> item = DocumentHubItems.document(ACCOUNT, DOCUMENT_ROW);
        assertThat(item).isEqualTo(Map.ofEntries(Map.entry("pk", s(PK)), Map.entry("sk", s("DOC#" + DOCUMENT)),
                Map.entry("type", s("DOC")), Map.entry("schemaVersion", n(1)), Map.entry("title", s("My  Title")),
                Map.entry("titleNorm", s("my title")), Map.entry("categoryId", s(CATEGORY)),
                Map.entry("sizeBytes", n(20)), Map.entry("version", n(5)), Map.entry("contentVersion", n(4)),
                Map.entry("source", s("MCP")), Map.entry("createdAt", n(1_700_000_000_001L)),
                Map.entry("updatedAt", n(1_700_000_000_002L))));
        assertThat(DocumentHubItems.toDocument(item)).isEqualTo(DOCUMENT_ROW);
    }

    @Test
    void storedComparisonTitleIsUsedAsIs() {
        Map<String, AttributeValue> item = new HashMap<>(DocumentHubItems.document(ACCOUNT, DOCUMENT_ROW));
        item.put("titleNorm", s("older rule"));
        assertThat(DocumentHubItems.toDocument(item).document().title().normalized()).isEqualTo("older rule");
    }

    /** 지움 표시는 속성이 이 여섯 개뿐이다. 제목, 본문, 카테고리 이름을 넣으면 여기서 깨진다. */
    @Test
    void deletionMarkerHasOnlyTheContractAttributes() {
        Instant deletedAt = Instant.ofEpochMilli(1_700_000_000_123L);
        Map<String, AttributeValue> item = DocumentHubItems.deletionMarker(ACCOUNT, DOCUMENT_ID, deletedAt);
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("DEL#" + DOCUMENT), "type", s("DEL"),
                "schemaVersion", n(1), "deletedAt", n(1_700_000_000_123L),
                "ttl", n(Math.ceilDiv(1_700_000_000_123L + 3_456_000_000L, 1000L))));
        assertThat(item.keySet()).containsExactlyInAnyOrder("pk", "sk", "type", "schemaVersion", "deletedAt", "ttl");
    }

    /** ttl은 지운 시각 + 40일을 초로 올림한 값이다. 초 경계 앞뒤를 모두 본다. */
    @Test
    void deletionMarkerTtlRoundsUpFromTheDeletionPlusFortyDays() {
        long fortyDaysMillis = 40L * 24 * 60 * 60 * 1000;
        long exactSecond = 1_700_000_000_000L;
        assertThat(DocumentHubItems.deletionMarker(ACCOUNT, DOCUMENT_ID, Instant.ofEpochMilli(exactSecond))
                .get("ttl")).isEqualTo(n((exactSecond + fortyDaysMillis) / 1000));
        for (long offset : new long[] {1, 999, 1000}) {
            long deleted = exactSecond + offset;
            long expected = Math.ceilDiv(deleted + fortyDaysMillis, 1000L);
            assertThat(DocumentHubItems.deletionMarker(ACCOUNT, DOCUMENT_ID, Instant.ofEpochMilli(deleted))
                    .get("ttl")).isEqualTo(n(expected));
        }
        assertThat(DocumentHubItems.DELETION_MARKER_RETENTION).isEqualTo(Duration.ofDays(40));
    }

    @Test
    void bodyIncludingAnEmptyOne() {
        Map<String, AttributeValue> item = DocumentHubItems.body(ACCOUNT, DOCUMENT_ID, new BodyRow("# 글\r\n", 4));
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("BODY#" + DOCUMENT), "type", s("BODY"),
                "schemaVersion", n(1), "content", s("# 글\r\n"), "version", n(4)));
        assertThat(DocumentHubItems.toBody(item)).isEqualTo(new BodyRow("# 글\r\n", 4));

        BodyRow empty = new BodyRow("", 1);
        assertThat(DocumentHubItems.toBody(DocumentHubItems.body(ACCOUNT, DOCUMENT_ID, empty))).isEqualTo(empty);
    }

    @Test
    void idempotencyRecord() {
        IdempotencyRow row = new IdempotencyRow("f1", DOCUMENT_ID.value(), CREATED);
        Map<String, AttributeValue> item =
                DocumentHubItems.idempotency(ACCOUNT, Operation.DOCUMENT_CREATE, "k1", row);
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("IDEM#document.create#k1"), "type", s("IDEM"),
                "schemaVersion", n(1), "fingerprint", s("f1"), "resultId", s(DOCUMENT),
                "expiresAt", n(1_700_000_000_001L), "ttl", n(1_700_000_001L)));
        assertThat(DocumentHubItems.toIdempotency(item)).isEqualTo(row);
        assertThat(DocumentHubItems.idempotencyKey(ACCOUNT, Operation.CATEGORY_CREATE, "k1"))
                .containsEntry("sk", s("IDEM#category.create#k1"));
    }

    @Test
    void contentFingerprint() {
        ContentFingerprintRow row = new ContentFingerprintRow(DOCUMENT_ID, Instant.ofEpochSecond(1_700_000_000L));
        Map<String, AttributeValue> item = DocumentHubItems.contentFingerprint(ACCOUNT, "f1", row);
        assertThat(item).isEqualTo(Map.of("pk", s(PK), "sk", s("IDEM#mcp-fp#f1"), "type", s("MCP_FP"),
                "schemaVersion", n(1), "resultId", s(DOCUMENT), "expiresAt", n(1_700_000_000_000L),
                "ttl", n(1_700_000_000L)));
        assertThat(DocumentHubItems.toContentFingerprint(item)).isEqualTo(row);
    }

    @Test
    void everyMissingOrMistypedAttributeIsCorruptAndItsValueIsNotRevealed() {
        rejectsDamage(DocumentHubItems.usage(ACCOUNT, new StorageUsage(20, 1, 2, false, OptionalLong.of(5))),
                DocumentHubItems::toUsage, Set.of("limitBytes"));
        rejectsDamage(DocumentHubItems.category(ACCOUNT, CATEGORY_ROW), DocumentHubItems::toCategory, Set.of());
        rejectsDamage(DocumentHubItems.categoryName(ACCOUNT, "h", CATEGORY_ID),
                DocumentHubItems::toCategoryName, Set.of());
        rejectsDamage(DocumentHubItems.document(ACCOUNT, DOCUMENT_ROW), DocumentHubItems::toDocument, Set.of());
        rejectsDamage(DocumentHubItems.body(ACCOUNT, DOCUMENT_ID, new BodyRow("x", 1)),
                DocumentHubItems::toBody, Set.of());
        rejectsDamage(DocumentHubItems.idempotency(ACCOUNT, Operation.DOCUMENT_CREATE, "k",
                new IdempotencyRow("f", DOCUMENT_ID.value(), CREATED)), DocumentHubItems::toIdempotency, Set.of());
        rejectsDamage(DocumentHubItems.contentFingerprint(ACCOUNT, "f",
                new ContentFingerprintRow(DOCUMENT_ID, CREATED)), DocumentHubItems::toContentFingerprint, Set.of());
    }

    @Test
    void valuesOutsideTheContractAreCorrupt() {
        Map<String, AttributeValue> document = DocumentHubItems.document(ACCOUNT, DOCUMENT_ROW);
        for (var damage : List.of(Map.entry("type", s("BODY")), Map.entry("schemaVersion", n(2)),
                Map.entry("contentVersion", n(6)), Map.entry("contentVersion", n(0)), Map.entry("version", n(1L << 40)),
                Map.entry("sizeBytes", n(-1)), Map.entry("version", AttributeValue.fromN("5.5")),
                Map.entry("source", s("web")), Map.entry("title", s("")), Map.entry("categoryId", s("1-1-1-1-1")),
                Map.entry("sk", s("DOC#secret-value")))) {
            Map<String, AttributeValue> item = new HashMap<>(document);
            item.put(damage.getKey(), damage.getValue());
            assertThatThrownBy(() -> DocumentHubItems.toDocument(item)).as(damage.toString())
                    .isInstanceOf(CorruptItemException.class).hasMessage("DOC." + damage.getKey());
        }
        Map<String, AttributeValue> usage = new HashMap<>(DocumentHubItems.usage(ACCOUNT, USAGE));
        usage.put("status", s("open"));
        assertThatThrownBy(() -> DocumentHubItems.toUsage(usage)).isInstanceOf(CorruptItemException.class);

        Map<String, AttributeValue> zeroLimit = new HashMap<>(DocumentHubItems.usage(ACCOUNT, USAGE));
        zeroLimit.put("limitBytes", n(0));
        assertThatThrownBy(() -> DocumentHubItems.toUsage(zeroLimit))
                .isInstanceOf(CorruptItemException.class).hasMessage("USAGE.limitBytes");
    }

    @Test
    void timesThatWouldLosePrecisionAreNotStored() {
        ContentFingerprintRow row = new ContentFingerprintRow(DOCUMENT_ID, CREATED.plusNanos(1));
        assertThatThrownBy(() -> DocumentHubItems.contentFingerprint(ACCOUNT, "f", row))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 키는 조회 조건으로 이미 확인됐고 ttl은 DynamoDB만 쓴다. 그 밖의 속성은 모두 확인한다. */
    private static void rejectsDamage(Map<String, AttributeValue> item,
                                      Function<Map<String, AttributeValue>, ?> decode, Set<String> optional) {
        for (String name : item.keySet()) {
            if (Set.of("pk", "sk", "ttl").contains(name)) {
                continue;
            }
            Map<String, AttributeValue> mistyped = new HashMap<>(item);
            mistyped.put(name, AttributeValue.fromBool(true));
            assertThatThrownBy(() -> decode.apply(mistyped)).as(name)
                    .isInstanceOf(CorruptItemException.class).hasMessageEndingWith("." + name);
            if (!optional.contains(name)) {
                Map<String, AttributeValue> missing = new HashMap<>(item);
                missing.remove(name);
                assertThatThrownBy(() -> decode.apply(missing)).as(name)
                        .isInstanceOf(CorruptItemException.class).hasMessageEndingWith("." + name);
            }
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }
}
