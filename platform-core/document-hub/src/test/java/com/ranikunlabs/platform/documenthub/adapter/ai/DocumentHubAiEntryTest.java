package com.ranikunlabs.platform.documenthub.adapter.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.InMemoryDocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MCP 서버의 문서 도구 처리기(oh-my-ai {@code server/document-hub/tools.mjs})와 형식이 맞는지 확인한다.
 * 요청 예는 그 처리기가 실제로 보낸 것이며 계정 번호만 UUID로 바꿨다.
 */
class DocumentHubAiEntryTest {

    private static final String ALICE = "11111111-1111-4111-8111-111111111111";
    private static final String BOB = "22222222-2222-4222-8222-222222222222";
    private static final String BOTH = "mcp:read documents:read documents:create";
    private static final String MCP = "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:mcp";
    private static final int MAX_CONTENT = 102_400;
    private static final String SECRET = "비밀문구-zxq";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final InMemoryDocumentHubStore memory = new InMemoryDocumentHubStore();
    private final List<RequestKind> counted = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    /** 저장소를 부른 뒤에 끼어드는 고장. */
    private RuntimeException afterStore;
    private RuntimeException limiterFailure;

    private final DocumentHubStore store = (DocumentHubStore) Proxy.newProxyInstance(
            DocumentHubStore.class.getClassLoader(), new Class<?>[] {DocumentHubStore.class},
            (proxy, method, arguments) -> {
                try {
                    Object result = method.invoke(memory, arguments);
                    if (afterStore != null) {
                        throw afterStore;
                    }
                    return result;
                } catch (InvocationTargetException exception) {
                    throw exception.getCause();
                }
            });
    private final DocumentHubLimits limits = new DocumentHubLimits(250_000, 3, 5, MAX_CONTENT);
    private final DocumentHubAiEntry entry = new DocumentHubAiEntry((account, kind) -> {
        counted.add(kind);
        if (limiterFailure != null) {
            throw limiterFailure;
        }
    }, new CategoryService(store, UUID::randomUUID, Clock.systemUTC(), limits),
            new DocumentService(store, UUID::randomUUID, Clock.systemUTC(), limits), new SearchService(store),
            new UsageService(store, limits));

    @BeforeEach
    void captureLogs() {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        logs.start();
        root.addAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.ranikunlabs")).setLevel(Level.TRACE);
    }

    @AfterEach
    void stopLogs() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        ((Logger) LoggerFactory.getLogger("com.ranikunlabs")).setLevel(null);
    }

    // ---- 여섯 동작과 형식 ----

    @Test
    void theSixOperationsAnswerInTheShapeTheMcpServerReads() {
        var category = ok("""
                {"contractVersion":1,"operation":"category.create","caller":%s,"requestId":"c-1","body":{"name":"업무"}}""");
        assertThat(keys(category)).containsExactlyInAnyOrder("category", "replayed");
        assertThat(category.get("replayed").booleanValue()).isFalse();
        assertThat(category.get("category").get("name").stringValue()).isEqualTo("업무");
        String categoryId = category.get("category").get("id").stringValue();

        var created = ok("""
                {"contractVersion":1,"operation":"document.create","caller":%s,"requestId":"req-1",\
                "body":{"title":"제목","categoryId":"CAT","content":"본문"}}""".replace("CAT", categoryId));
        assertThat(keys(created)).containsExactlyInAnyOrder("document", "replayed");
        assertThat(keys(created.get("document"))).containsExactlyInAnyOrder("id", "title", "categoryId", "sizeBytes",
                "version", "source", "createdAt", "updatedAt");
        assertThat(created.get("document").get("source").stringValue()).isEqualTo("mcp");
        String documentId = created.get("document").get("id").stringValue();

        var categories = ok("{\"contractVersion\":1,\"operation\":\"category.list\",\"caller\":%s,\"body\":{}}");
        assertThat(keys(categories)).containsExactly("items");
        assertThat(keys(categories.get("items").get(0))).contains("id", "name", "documentCount");

        var found = ok("{\"contractVersion\":1,\"operation\":\"document.search\",\"caller\":%s,\"body\":{\"limit\":10}}");
        assertThat(keys(found)).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(found.get("nextCursor").isNull()).isTrue();
        assertThat(found.get("items").get(0).get("id").stringValue()).isEqualTo(documentId);

        var read = ok("{\"contractVersion\":1,\"operation\":\"document.get\",\"caller\":%s,\"body\":{\"documentId\":\"DOC\"}}"
                .replace("DOC", documentId));
        assertThat(keys(read)).containsExactlyInAnyOrder("document", "content");
        assertThat(read.get("content").stringValue()).isEqualTo("본문");

        var usage = ok("{\"contractVersion\":1,\"operation\":\"usage.get\",\"caller\":%s,\"body\":{}}");
        assertThat(keys(usage)).containsExactlyInAnyOrder("usedPercent", "state", "documentCount", "categoryCount");
        assertThat(usage.get("state").stringValue()).isEqualTo("normal");

        assertThat(counted).containsExactly(RequestKind.AI_CREATE, RequestKind.AI_CREATE, RequestKind.READ,
                RequestKind.READ, RequestKind.READ, RequestKind.READ);
    }

    @Test
    void searchPagesWithTheReturnedCursor() {
        String category = category(ALICE);
        for (int i = 0; i < 3; i++) {
            document(ALICE, category, "보고서 " + i, "본문 " + i);
        }
        var first = result(send(request(ALICE, "document.search", Map.of("q", "보고서", "categoryId", category, "limit", 2))));
        assertThat(first.get("items").size()).isEqualTo(2);
        var body = Map.of("q", "보고서", "categoryId", category, "limit", 2,
                "cursor", first.get("nextCursor").stringValue());
        assertThat(result(send(request(ALICE, "document.search", body))).get("items").size()).isEqualTo(1);
        assertError(send(request(ALICE, "document.search", Map.of("cursor", "x"))), "INVALID_CURSOR", null);
    }

    @Test
    void repeatingACreationReturnsTheFirstResult() {
        String category = category(ALICE);
        var request = create(ALICE, category, "제목", "본문", "same");
        String id = result(send(request)).get("document").get("id").stringValue();
        var again = result(send(request));
        assertThat(again.get("replayed").booleanValue()).isTrue();
        assertThat(again.get("document").get("id").stringValue()).isEqualTo(id);
        // AI가 새 키로 같은 글을 다시 보내도 하나만 남는다.
        assertThat(result(send(create(ALICE, category, "제목", "본문", "other"))).get("replayed").booleanValue()).isTrue();
        assertError(send(create(ALICE, category, "제목", "다른 본문", "same")), "IDEMPOTENCY_KEY_REUSED", null);
        assertThat(documentsOf(ALICE)).isEqualTo(1);
    }

    @Test
    void theLargestDocumentFitsEvenWhenEveryCharacterIsEscaped() {
        String category = category(ALICE);
        // 한 글자가 여섯 글자로 늘어나는 경우.
        String content = "\u0001".repeat(MAX_CONTENT);
        String id = document(ALICE, category, "큰 글", content);
        byte[] reply = send(request(ALICE, "document.get", Map.of("documentId", id)));
        assertThat(reply.length).isLessThan(655_360); // 부르는 쪽이 받는 최대 크기
        assertThat(result(reply).get("content").stringValue()).isEqualTo(content);
        assertError(send(create(ALICE, category, "더 큰 글", "a".repeat(MAX_CONTENT + 1), "big")), "DOCUMENT_TOO_LARGE", null);
    }

    // ---- 거부 ----

    @ParameterizedTest
    @ValueSource(strings = {"document.update", "document.delete", "document.move", "category.rename", "category.delete",
            "document.download", "Document.get", "document.get ", "", "account.delete"})
    void changesAndUnknownOperationsAreRefusedAlike(String operation) {
        String category = category(ALICE);
        String id = document(ALICE, category, "제목", "본문");
        counted.clear();
        assertThat(send(request(ALICE, operation, Map.of("documentId", id, "categoryId", category, "expectedVersion", 1))))
                .asString(StandardCharsets.UTF_8).isEqualTo("{\"error\":\"INVALID_REQUEST\",\"ok\":false}");
        assertThat(counted).isEmpty();
        assertThat(documentsOf(ALICE)).isEqualTo(1);
    }

    @Test
    void requestsOutsideTheContractAreRefusedWithoutNamingTheProblem() {
        List<Consumer<ObjectNode>> broken = List.of(
                r -> r.put("contractVersion", 2),
                r -> r.put("contractVersion", "1"),
                r -> r.put("contractVersion", 1.0),
                r -> r.remove("contractVersion"),
                r -> r.remove("operation"),
                r -> r.put("operation", 1),
                r -> r.remove("body"),
                r -> r.put("body", "{}"),
                r -> r.putNull("body"),
                r -> r.put("accountId", BOB),
                r -> r.put(SECRET, 1),
                r -> r.put("requestId", "조회에는 없는 항목"),
                r -> r.remove("caller"),
                r -> r.put("caller", ALICE),
                r -> ((ObjectNode) r.get("caller")).put(SECRET, 1),
                r -> ((ObjectNode) r.get("caller")).put("grantId", 1),
                r -> ((ObjectNode) r.get("caller")).putNull("clientId"),
                r -> ((ObjectNode) r.get("caller")).remove("accountId"),
                r -> ((ObjectNode) r.get("caller")).remove("scope"),
                r -> ((ObjectNode) r.get("caller")).put("accountId", "acct-alice"),
                r -> ((ObjectNode) r.get("caller")).put("accountId", "1-1-1-1-1"),
                r -> ((ObjectNode) r.get("body")).put(SECRET, 1),
                r -> ((ObjectNode) r.get("body")).put("accountId", BOB));
        for (int i = 0; i < broken.size(); i++) {
            ObjectNode request = request(ALICE, "usage.get", Map.of());
            broken.get(i).accept(request);
            assertThat(send(request)).as("case " + i).asString(StandardCharsets.UTF_8)
                    .isEqualTo("{\"error\":\"INVALID_REQUEST\",\"ok\":false}");
        }
        String valid = request(ALICE, "usage.get", Map.of()).toString();
        for (String raw : List.of("", "null", "[]", "{", valid + "{}", valid.replace("\"body\":", "\"body\":{},\"body\":"),
                " ".repeat(655_360) + valid)) {
            assertError(send(raw.getBytes(StandardCharsets.UTF_8)), "INVALID_REQUEST", null);
        }
    }

    @Test
    void wrongInputNamesTheFieldOfTheContract() {
        String category = category(ALICE);
        assertError(send(request(ALICE, "document.get", Map.of("documentId", "x"))), "INVALID_REQUEST", "documentId");
        assertError(send(request(ALICE, "document.get", Map.of())), "INVALID_REQUEST", "documentId");
        assertError(send(request(ALICE, "document.search", Map.of("limit", "10"))), "INVALID_REQUEST", "limit");
        assertError(send(request(ALICE, "document.search", Map.of("limit", 0))), "INVALID_REQUEST", "limit");
        assertError(send(request(ALICE, "document.search", Map.of("q", "가".repeat(101)))), "INVALID_REQUEST", "q");
        assertError(send(create(ALICE, "x", "제목", "본문", "k")), "INVALID_REQUEST", "categoryId");
        assertError(send(create(ALICE, category, "", "본문", "k")), "INVALID_REQUEST", "title");
        assertError(send(create(ALICE, category, "제목", "본문", " ")), "INVALID_REQUEST", "requestId");
        ObjectNode withoutKey = create(ALICE, category, "제목", "본문", "k");
        withoutKey.remove("requestId");
        assertError(send(withoutKey), "INVALID_REQUEST", "requestId");
        assertThat(documentsOf(ALICE)).isZero();
    }

    @Test
    void eachOperationNeedsItsOwnScope() {
        String category = category(ALICE);
        counted.clear();
        var reads = List.of("category.list", "document.search", "usage.get");
        for (String scope : List.of("", "mcp:read", "documents:create", "documents:reader", "documents:read,documents:create",
                "DOCUMENTS:READ", "documents:*")) {
            for (String operation : reads) {
                assertError(send(scoped(request(ALICE, operation, Map.of()), scope)), "RECONNECT_REQUIRED", null);
            }
        }
        for (String scope : List.of("", "mcp:read", "documents:read")) {
            assertError(send(scoped(create(ALICE, category, "제목", "본문", "k"), scope)), "RECONNECT_REQUIRED", null);
        }
        assertThat(counted).isEmpty();
        assertThat(documentsOf(ALICE)).isZero();
        counted.clear();
        result(send(scoped(request(ALICE, "usage.get", Map.of()), "documents:read")));
        result(send(scoped(create(ALICE, category, "제목", "본문", "k"), "documents:create")));
    }

    @Test
    void onlyTheMcpAliasIsAccepted() {
        assertThat(DocumentHubAiEntry.isMcpAlias(MCP)).isTrue();
        assertThat(DocumentHubAiEntry.isMcpAlias(MCP.replace("arn:aws:", "arn:aws-cn:"))).isTrue();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "mcp", "example-document-hub:mcp",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:mcp",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:web",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:7",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:$LATEST",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:MCP",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:web:mcp",
            "arn:aws:lambda:ap-northeast-2:111122223333:function:example-document-hub:mcp\n",
            "arn:aws:s3:ap-northeast-2:111122223333:function:example-document-hub:mcp"})
    void otherAliasesAreRefusedBeforeReadingTheRequest(String arn) throws IOException {
        assertThat(DocumentHubAiEntry.isMcpAlias(arn)).isFalse();
        var unread = new InputStream() {
            @Override
            public int read() {
                throw new AssertionError("요청을 읽었다");
            }
        };
        var reply = new ByteArrayOutputStream();
        entry.answer(arn, unread, reply);
        assertError(reply.toByteArray(), "INVALID_REQUEST", null);
        assertThat(counted).isEmpty();
    }

    // ---- 격리, 횟수 제한, 고장 ----

    @Test
    void anotherAccountSeesNothing() {
        String category = category(ALICE);
        String id = document(ALICE, category, "제목", "본문");
        assertError(send(request(BOB, "document.get", Map.of("documentId", id))), "DOCUMENT_NOT_FOUND", null);
        assertThat(documentsOf(BOB)).isZero();
        assertThat(result(send(request(BOB, "category.list", Map.of()))).get("items").size()).isZero();
        assertThat(result(send(request(BOB, "usage.get", Map.of()))).get("documentCount").intValue()).isZero();
        assertError(send(create(BOB, category, "제목", "본문", "req")), "CATEGORY_NOT_FOUND", null);
        // 같은 멱등 키도 계정마다 따로다.
        String own = category(BOB);
        assertThat(result(send(create(BOB, own, "제목", "본문", "req"))).get("replayed").booleanValue()).isFalse();
        assertThat(documentsOf(ALICE)).isEqualTo(1);
    }

    @Test
    void anotherAccountSearchFindsNothingEvenWithTheOwnersCategory() {
        String category = category(ALICE);
        document(ALICE, category, "비밀 보고서", "본문");
        assertThat(result(send(request(BOB, "document.search", Map.of("q", "비밀", "categoryId", category))))
                .get("items").size()).isZero();
        assertThat(result(send(request(BOB, "document.search", Map.of("q", "비밀")))).get("items").size()).isZero();
        assertThat(documentsOf(ALICE)).isEqualTo(1);
    }

    @Test
    void overTheRequestLimitNothingRuns() {
        String category = category(ALICE);
        limiterFailure = new RequestLimitExceededException(7);
        assertThat(send(create(ALICE, category, "제목", "본문", "k"))).asString(StandardCharsets.UTF_8)
                .isEqualTo("{\"error\":\"RATE_LIMITED\",\"ok\":false,\"retryAfterSeconds\":7}");
        limiterFailure = new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
        assertError(send(create(ALICE, category, "제목", "본문", "k")), "TEMPORARILY_UNAVAILABLE", null);
        limiterFailure = null;
        assertThat(documentsOf(ALICE)).isZero();
        // 형식이 틀린 요청도 한 번으로 센다.
        counted.clear();
        assertError(send(request(ALICE, "document.get", Map.of("documentId", "x"))), "INVALID_REQUEST", "documentId");
        assertThat(counted).containsExactly(RequestKind.READ);
    }

    @Test
    void anUnknownOutcomeIsNeverReportedAsSaved() {
        String category = category(ALICE);
        for (RuntimeException failure : List.of(new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE),
                new IllegalStateException(SECRET))) {
            afterStore = failure;
            // 저장은 됐지만 알 수 없는 상황이다.
            assertError(send(create(ALICE, category, "제목", "본문", "k")), "TEMPORARILY_UNAVAILABLE", null);
        }
        afterStore = null;
        assertThat(result(send(create(ALICE, category, "제목", "본문", "k"))).get("replayed").booleanValue()).isTrue();
        assertThat(documentsOf(ALICE)).isEqualTo(1);
    }

    @Test
    void logsAndErrorsNeverContainWhatTheUserWrote() {
        String category = result(send(keyed(request(ALICE, "category.create", Map.of("name", SECRET)), SECRET.substring(5))))
                .get("category").get("id").stringValue();
        result(send(create(ALICE, category, SECRET, SECRET, "zxq")));
        result(send(request(ALICE, "document.search", Map.of("q", SECRET))));
        List<byte[]> errors = new ArrayList<>();
        errors.add(send(request(ALICE, "document.search", Map.of("q", SECRET, "cursor", SECRET))));
        errors.add(send(request(ALICE, SECRET, Map.of(SECRET, SECRET))));
        errors.add(send(("{\"" + SECRET + "\":").getBytes(StandardCharsets.UTF_8)));
        assertThat(logs.list).isEmpty();
        afterStore = new IllegalStateException(SECRET, new RuntimeException(SECRET));
        errors.add(send(create(ALICE, category, SECRET, SECRET, "zxq-2")));
        assertThat(errors).allSatisfy(reply -> assertThat(new String(reply, StandardCharsets.UTF_8)).doesNotContain("zxq"));
        assertThat(logs.list).hasSize(1).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).contains("IllegalStateException").doesNotContain("zxq", ALICE, category);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    // ---- 도우미 ----

    private static ObjectNode request(String account, String operation, Map<String, ?> body) {
        ObjectNode request = JSON.createObjectNode();
        request.put("contractVersion", 1).put("operation", operation);
        request.set("caller", caller(account));
        request.set("body", JSON.valueToTree(body));
        return request;
    }

    private static JsonNode caller(String account) {
        return JSON.valueToTree(Map.of("accountId", account, "clientId", "client-a", "grantId", "grant-a", "scope", BOTH));
    }

    private static ObjectNode keyed(ObjectNode request, String requestId) {
        return request.put("requestId", requestId);
    }

    private static ObjectNode scoped(ObjectNode request, String scope) {
        ((ObjectNode) request.get("caller")).put("scope", scope);
        return request;
    }

    private static ObjectNode create(String account, String category, String title, String content, String requestId) {
        return keyed(request(account, "document.create",
                Map.of("title", title, "categoryId", category, "content", content)), requestId);
    }

    private String category(String account) {
        return result(send(keyed(request(account, "category.create", Map.of("name", "업무")), "c-1")))
                .get("category").get("id").stringValue();
    }

    private String document(String account, String category, String title, String content) {
        return result(send(create(account, category, title, content, UUID.randomUUID().toString())))
                .get("document").get("id").stringValue();
    }

    private int documentsOf(String account) {
        return memory.findDocuments(new AccountId(UUID.fromString(account))).size();
    }

    private JsonNode ok(String template) {
        return result(send(template.replace("%s", caller(ALICE).toString()).getBytes(StandardCharsets.UTF_8)));
    }

    private byte[] send(ObjectNode request) {
        return send(request.toString().getBytes(StandardCharsets.UTF_8));
    }

    private byte[] send(byte[] request) {
        var reply = new ByteArrayOutputStream();
        try {
            entry.answer(MCP, new ByteArrayInputStream(request), reply);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
        return reply.toByteArray();
    }

    private static JsonNode result(byte[] reply) {
        JsonNode node = JSON.readTree(reply);
        assertThat(node.get("ok").booleanValue()).as(node.toString()).isTrue();
        assertThat(keys(node)).containsExactlyInAnyOrder("ok", "result");
        return node.get("result");
    }

    private static void assertError(byte[] reply, String code, String field) {
        JsonNode node = JSON.readTree(reply);
        assertThat(node.get("ok").booleanValue()).as(node.toString()).isFalse();
        assertThat(node.get("error").stringValue()).isEqualTo(code);
        assertThat(node.has("field") ? node.get("field").stringValue() : null).isEqualTo(field);
        assertThat(node.has("result")).isFalse();
    }

    private static List<String> keys(JsonNode node) {
        return List.copyOf(node.propertyNames());
    }
}
