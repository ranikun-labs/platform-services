package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.BodyRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.CategoryRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.DocumentRow;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.UsageRow;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.DocumentWithContent;
import com.ranikunlabs.platform.documenthub.domain.StorageUsage;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 DynamoDB 엔진(DynamoDB Local 2.5.2)으로 읽기를 시험한다. Docker가 없으면 건너뛰지 않고 실패한다.
 * 자격증명은 더미 값이고 컨테이너 주소로만 연결한다.
 *
 * <p>로컬 엔진이 스스로 만들지 않는 상황(중간 실패, 처리되지 않은 키)은 {@link #watched}로 끼워 넣는다.
 */
@Tag("real-engine")
class DocumentHubItemReaderIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final String TABLE = "document-hub-it";
    private static final Instant NOW = Instant.ofEpochMilli(1_700_000_000_123L);

    private static DynamoDbClient client;

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final List<Object> requests = new ArrayList<>();

    @BeforeAll
    static void createTable() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(request -> request.tableName(TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("PK").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("SK").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("PK").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("SK").keyType(KeyType.RANGE).build()));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    // ---- 목록 ----

    @Test
    void listsLargerThanOneMegabyteAreReadToTheEnd() {
        // 비교용 제목은 원래 제목보다 훨씬 길어질 수 있다. 문서 200개로도 한 번에 읽는 양을 넘는다.
        List<Document> stored = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Document document = document("\uFDFA".repeat(197) + i, 1);
            put(DocumentHubItems.document(account, new DocumentRow(document, 1)));
            stored.add(document);
        }

        assertThat(reader().findDocuments(account)).containsExactlyInAnyOrderElementsOf(stored);
        assertThat(requests).hasSizeGreaterThan(1);
    }

    @Test
    void smallPagesLoseNothing() {
        List<Category> categories = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            categories.add(putCategory("분류 " + i));
        }
        DocumentHubItemReader reader = new DocumentHubItemReader(watched(result -> result), TABLE, 2);

        assertThat(reader.findCategories(account)).containsExactlyInAnyOrderElementsOf(categories);
        assertThat(requests).hasSize(4);
    }

    @Test
    void failureOnALaterPageIsNotAShorterList() {
        for (int i = 0; i < 5; i++) {
            putCategory("분류 " + i);
        }
        DocumentHubItemReader reader = new DocumentHubItemReader(watched(result -> {
            if (requests.size() == 2) {
                throw ProvisionedThroughputExceededException.builder().message("slow down").build();
            }
            return result;
        }), TABLE, 2);

        assertUnavailable(() -> reader.findCategories(account));
    }

    @Test
    void listsReadOnlyTheirOwnKindOfItemWithStrongConsistency() {
        Category category = putCategory("업무");
        Document document = document("제목", 1);
        putPair(document, 1, "본문", 1);
        // 목록이 본문을 건드리면 이 손상된 항목에서 실패한다.
        damage(DocumentHubItems.bodyKey(account, document.id()), "type", AttributeValue.fromS("?"));

        assertThat(reader().findCategories(account)).containsExactly(category);
        assertThat(reader().findDocuments(account)).containsExactly(document);
        assertThat(requests).hasSize(2).allSatisfy(request -> {
            assertThat(request).isInstanceOf(QueryRequest.class);
            assertThat(((QueryRequest) request).consistentRead()).isTrue();
        });
        assertThat(requests).extracting(request ->
                ((QueryRequest) request).expressionAttributeValues().get(":prefix").s())
                .containsExactly("CAT#", "DOC#");
    }

    @Test
    void oneCorruptItemFailsTheWholeList() {
        putCategory("정상");
        Category broken = putCategory("손상");
        damage(DocumentHubItems.categoryKey(account, broken.id()), "version", AttributeValue.fromS("1"));

        assertUnavailable(() -> reader().findCategories(account));
    }

    // ---- 다른 계정 ----

    @Test
    void otherAccountsSeeNothing() {
        putCategory("업무");
        Document document = document("제목", 1);
        putPair(document, 1, "본문", 1);
        put(DocumentHubItems.usage(account, new UsageRow(new StorageUsage(9, 1, 1, false), OptionalLong.empty())));
        AccountId stranger = new AccountId(UUID.randomUUID());

        assertThat(reader().findCategories(stranger)).isEmpty();
        assertThat(reader().findDocuments(stranger)).isEmpty();
        assertThat(reader().findDocument(stranger, document.id())).isEmpty();
        assertThat(reader().findUsage(stranger)).isEqualTo(StorageUsage.EMPTY);
    }

    // ---- 문서 한 개 ----

    @Test
    void documentIsReadWithItsBody() {
        Document document = document("제목", 1);
        putPair(document, 1, "", 1);

        assertThat(reader().findDocument(account, document.id()))
                .contains(new DocumentWithContent(document, ""));
        assertThat(requests).singleElement().isInstanceOfSatisfying(BatchGetItemRequest.class, request ->
                assertThat(request.requestItems().get(TABLE).consistentRead()).isTrue());
    }

    @Test
    void titleOnlyChangeKeepsTheOlderBodyReadable() {
        Document document = document("바꾼 제목", 3);
        putPair(document, 1, "본문", 1);

        assertThat(reader().findDocument(account, document.id()))
                .contains(new DocumentWithContent(document, "본문"));
        assertThat(requests).hasSize(1);
    }

    @Test
    void bodyLeftWithoutItsDocumentIsNotFound() {
        DocumentId id = new DocumentId(UUID.randomUUID());
        put(DocumentHubItems.body(account, id, new BodyRow("본문", 1)));

        assertThat(reader().findDocument(account, id)).isEmpty();
        assertThat(requests).hasSize(1);
    }

    @Test
    void missingBodyIsUnavailableAfterOneMoreRead() {
        Document document = document("제목", 1);
        put(DocumentHubItems.document(account, new DocumentRow(document, 1)));

        assertUnavailable(() -> reader().findDocument(account, document.id()));
        assertThat(requests).hasSize(2);
    }

    @Test
    void missingBodyIsNotFoundWhenTheDocumentIsGoneOnTheSecondRead() {
        Document document = document("제목", 1);
        put(DocumentHubItems.document(account, new DocumentRow(document, 1)));
        DocumentHubItemReader reader = readerAfterFirstCall(() -> client.deleteItem(request -> request
                .tableName(TABLE).key(DocumentHubItems.documentKey(account, document.id()))));

        assertThat(reader.findDocument(account, document.id())).isEmpty();
        assertThat(requests).hasSize(2);
    }

    @Test
    void mismatchedVersionsAreReadOnceMoreFromTheStart() {
        Document document = document("제목", 2);
        putPair(document, 2, "이전", 1);
        DocumentHubItemReader reader = readerAfterFirstCall(() ->
                put(DocumentHubItems.body(account, document.id(), new BodyRow("새 본문", 2))));

        assertThat(reader.findDocument(account, document.id()))
                .contains(new DocumentWithContent(document, "새 본문"));
        assertThat(requests).hasSize(2).allSatisfy(request ->
                assertThat(((BatchGetItemRequest) request).requestItems().get(TABLE).keys()).hasSize(2));
    }

    @Test
    void versionsThatStayMismatchedAreUnavailable() {
        Document document = document("제목", 2);
        putPair(document, 2, "이전", 1);

        assertUnavailable(() -> reader().findDocument(account, document.id()));
        assertThat(requests).hasSize(2);
    }

    @Test
    void corruptDocumentOrBodyIsUnavailable() {
        Document document = document("제목", 1);
        putPair(document, 1, "본문", 1);
        damage(DocumentHubItems.bodyKey(account, document.id()), "content", AttributeValue.fromBool(true));
        assertUnavailable(() -> reader().findDocument(account, document.id()));

        putPair(document, 1, "본문", 1);
        damage(DocumentHubItems.documentKey(account, document.id()), "schemaVersion", AttributeValue.fromN("2"));
        assertUnavailable(() -> reader().findDocument(account, document.id()));
    }

    @Test
    void unprocessedKeysAreRequestedAgain() {
        Document document = document("제목", 1);
        putPair(document, 1, "본문", 1);
        Map<String, AttributeValue> bodyKey = DocumentHubItems.bodyKey(account, document.id());
        DocumentHubItemReader reader = new DocumentHubItemReader(watched(result ->
                requests.size() == 1 ? unprocessed((BatchGetItemResponse) result, bodyKey) : result), TABLE);

        assertThat(reader.findDocument(account, document.id()))
                .contains(new DocumentWithContent(document, "본문"));
        assertThat(requests).hasSize(2);
        KeysAndAttributes again = ((BatchGetItemRequest) requests.get(1)).requestItems().get(TABLE);
        assertThat(again.keys()).containsExactly(bodyKey);
        assertThat(again.consistentRead()).isTrue();
    }

    @Test
    void keysThatStayUnprocessedAreNotTreatedAsMissing() {
        DocumentId absent = new DocumentId(UUID.randomUUID());
        Map<String, AttributeValue> key = DocumentHubItems.documentKey(account, absent);
        DocumentHubItemReader reader = new DocumentHubItemReader(
                watched(result -> unprocessed((BatchGetItemResponse) result, key)), TABLE);

        assertUnavailable(() -> reader.findDocument(account, absent));
        assertThat(requests).hasSize(3);
    }

    // ---- 사용량 ----

    @Test
    void usageIsReadWithStrongConsistencyAndCorruptionIsNotAnEmptyAccount() {
        StorageUsage usage = new StorageUsage(1234, 5, 2, true);
        put(DocumentHubItems.usage(account, new UsageRow(usage, OptionalLong.of(99))));

        assertThat(reader().findUsage(account)).isEqualTo(usage);
        assertThat(requests).singleElement().isInstanceOfSatisfying(GetItemRequest.class,
                request -> assertThat(request.consistentRead()).isTrue());

        damage(DocumentHubItems.usageKey(account), "usedBytes", AttributeValue.fromN("-1"));
        assertUnavailable(() -> reader().findUsage(account));
    }

    @Test
    void missingTableIsUnavailable() {
        DocumentHubItemReader reader = new DocumentHubItemReader(client, "no-such-table");
        assertUnavailable(() -> reader.findUsage(account));
        assertUnavailable(() -> reader.findDocuments(account));
        assertUnavailable(() -> reader.findDocument(account, new DocumentId(UUID.randomUUID())));
    }

    // ---- 도우미 ----

    private DocumentHubItemReader reader() {
        return new DocumentHubItemReader(watched(result -> result), TABLE);
    }

    private DocumentHubItemReader readerAfterFirstCall(Runnable change) {
        return new DocumentHubItemReader(watched(result -> {
            if (requests.size() == 1) {
                change.run();
            }
            return result;
        }), TABLE);
    }

    /** 요청을 기록하고, 실제 엔진의 응답을 돌려주기 전에 바꿀 기회를 준다. */
    private DynamoDbClient watched(UnaryOperator<Object> afterCall) {
        return (DynamoDbClient) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, arguments) -> {
                    requests.add(arguments[0]);
                    try {
                        return afterCall.apply(method.invoke(client, arguments));
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
    }

    private static BatchGetItemResponse unprocessed(BatchGetItemResponse response, Map<String, AttributeValue> key) {
        List<Map<String, AttributeValue>> others = response.responses().get(TABLE).stream()
                .filter(item -> !item.entrySet().containsAll(key.entrySet())).toList();
        return response.toBuilder().responses(Map.of(TABLE, others)).unprocessedKeys(Map.of(TABLE,
                KeysAndAttributes.builder().keys(List.of(key)).consistentRead(true).build())).build();
    }

    private static void assertUnavailable(ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOfSatisfying(DocumentHubException.class, exception ->
                assertThat(exception.code()).isEqualTo(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE));
    }

    private static Document document(String title, int version) {
        return new Document(new DocumentId(UUID.randomUUID()), DisplayText.documentTitle(title),
                new CategoryId(UUID.randomUUID()), 10, version, DocumentSource.WEB, NOW, NOW.plusMillis(version));
    }

    private Category putCategory(String name) {
        Category category = Category.create(new CategoryId(UUID.randomUUID()), DisplayText.categoryName(name), NOW);
        String nameHash = DocumentHubItems.nameHash(category.name());
        put(DocumentHubItems.category(account, new CategoryRow(category, nameHash)));
        put(DocumentHubItems.categoryName(account, nameHash, category.id()));
        return category;
    }

    private void putPair(Document document, int contentVersion, String content, int bodyVersion) {
        put(DocumentHubItems.document(account, new DocumentRow(document, contentVersion)));
        put(DocumentHubItems.body(account, document.id(), new BodyRow(content, bodyVersion)));
    }

    private static void put(Map<String, AttributeValue> item) {
        client.putItem(request -> request.tableName(TABLE).item(item));
    }

    private static void damage(Map<String, AttributeValue> key, String attribute, AttributeValue value) {
        Map<String, AttributeValue> item = new HashMap<>(client.getItem(request ->
                request.tableName(TABLE).key(key)).item());
        item.put(attribute, value);
        put(item);
    }
}
