package com.ranikunlabs.platform.documenthub.adapter.http;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.documenthub.adapter.json.JsonInput;
import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.InMemoryDocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.DispatcherServlet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 시험용 서버를 실제로 띄워 HTTP로 확인한다. 저장소는 메모리다. */
class DocumentHubHttpTest {

    private static final String CATEGORIES = DocumentHubController.BASE + "/categories";
    private static final String DOCUMENTS = DocumentHubController.BASE + "/documents";
    private static final String USAGE = DocumentHubController.BASE + "/usage";
    private static final int MAX_CONTENT = 102_400;
    private static final DocumentHubLimits LIMITS = new DocumentHubLimits(250_000, 3, 5, MAX_CONTENT);

    /** 이 계정의 저장소 호출은 일시 오류를 낸다. */
    private static final UUID UNAVAILABLE = UUID.randomUUID();
    /** 이 계정의 저장소 호출은 예상하지 못한 오류를 낸다. 메시지에 사용자 글이 섞여 있다. */
    private static final UUID BROKEN = UUID.randomUUID();
    /** 요청 횟수 한도를 넘은 계정과, 횟수를 세지 못하는 계정. */
    private static final UUID LIMITED = UUID.randomUUID();
    private static final UUID UNCOUNTED = UUID.randomUUID();
    private static final Map<UUID, List<RequestKind>> COUNTED = new ConcurrentHashMap<>();
    /** 저장소까지 간 계정. */
    private static final Set<UUID> STORED = ConcurrentHashMap.newKeySet();
    private static final String SECRET = "비밀제목-zxq";

    private static final InMemoryDocumentHubStore MEMORY = new InMemoryDocumentHubStore();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static ConfigurableApplicationContext verifying;
    private static ConfigurableApplicationContext denying;

    private final UUID me = UUID.randomUUID();

    @BeforeAll
    static void start() {
        verifying = SpringApplication.run(VerifyingServer.class, "--server.port=0",
                "--logging.level.org.springframework.web=DEBUG");
        denying = SpringApplication.run(DefaultServer.class, "--server.port=0",
                "--logging.level.org.springframework.web=DEBUG");
    }

    @AfterAll
    static void stop() {
        verifying.close();
        denying.close();
    }

    @Test
    void categoryLifecycle() throws Exception {
        var created = post(CATEGORIES, Map.of("name", "  업무 "));
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(keys(json(created)))
                .containsExactlyInAnyOrder("id", "name", "documentCount", "version", "createdAt", "updatedAt");
        assertThat(json(created).get("name").stringValue()).isEqualTo("업무");
        String path = CATEGORIES + "/" + id(created);

        var renamed = patch(path, Map.of("name", "개인", "expectedVersion", 1));
        assertThat(renamed.statusCode()).isEqualTo(200);
        assertThat(json(renamed).get("version").intValue()).isEqualTo(2);
        assertThat(json(get(CATEGORIES)).get("items").get(0).get("name").stringValue()).isEqualTo("개인");

        assertError(delete(path + "?expectedVersion=1"), 409, "VERSION_CONFLICT");
        var deleted = delete(path + "?expectedVersion=2");
        assertThat(deleted.statusCode()).isEqualTo(204);
        assertThat(deleted.body()).isEmpty();
        assertThat(json(get(CATEGORIES)).get("items").size()).isZero();
        assertError(delete(path + "?expectedVersion=2"), 404, "CATEGORY_NOT_FOUND");
    }

    @Test
    void documentLifecycle() throws Exception {
        String from = category("가");
        String to = category("나");
        var created = post(DOCUMENTS, document(from, "보고서", "# 본문"));
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(keys(json(created))).containsExactlyInAnyOrder("id", "title", "categoryId", "sizeBytes", "version",
                "source", "createdAt", "updatedAt");
        assertThat(json(created).get("source").stringValue()).isEqualTo("web");
        String path = DOCUMENTS + "/" + id(created);

        var moved = patch(path, Map.of("expectedVersion", 1, "categoryId", to, "content", "고친 본문"));
        assertThat(moved.statusCode()).isEqualTo(200);
        assertThat(keys(json(moved))).doesNotContain("content");
        assertThat(json(moved).get("categoryId").stringValue()).isEqualTo(to);

        var read = json(get(path));
        assertThat(keys(read)).containsExactlyInAnyOrder("document", "content");
        assertThat(read.get("content").stringValue()).isEqualTo("고친 본문");
        assertThat(read.get("document").get("title").stringValue()).isEqualTo("보고서");

        assertError(patch(path, Map.of("expectedVersion", 1, "title", "늦은 수정")), 409, "VERSION_CONFLICT");
        assertError(delete(path + "?expectedVersion=1"), 409, "VERSION_CONFLICT");
        assertError(delete(CATEGORIES + "/" + to + "?expectedVersion=1"), 409, "CATEGORY_NOT_EMPTY");
        assertThat(delete(path + "?expectedVersion=2").statusCode()).isEqualTo(204);
        assertError(get(path), 404, "DOCUMENT_NOT_FOUND");
    }

    @Test
    void listFiltersSearchesAndContinues() throws Exception {
        String work = category("업무");
        String home = category("개인");
        for (String title : List.of("회의 1", "회의 2", "회의 3")) {
            post(DOCUMENTS, document(work, title, ""));
        }
        post(DOCUMENTS, document(home, "회의 집", ""));

        String conditions = DOCUMENTS + "?categoryId=" + work + "&q=" + encode("회의") + "&limit=2";
        var first = json(get(conditions));
        assertThat(keys(first)).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(first.get("items").size()).isEqualTo(2);
        assertThat(keys(first.get("items").get(0))).doesNotContain("content");
        String cursor = first.get("nextCursor").stringValue();
        var second = json(get(conditions + "&cursor=" + cursor));
        assertThat(second.get("nextCursor").isNull()).isTrue();

        List<String> titles = new ArrayList<>();
        first.get("items").forEach(item -> titles.add(item.get("title").stringValue()));
        second.get("items").forEach(item -> titles.add(item.get("title").stringValue()));
        assertThat(titles).containsExactlyInAnyOrder("회의 1", "회의 2", "회의 3");

        assertError(get(DOCUMENTS + "?q=" + encode("다른 말") + "&cursor=" + cursor), 400, "INVALID_CURSOR");
        assertError(get(DOCUMENTS + "?cursor=abc"), 400, "INVALID_CURSOR");
    }

    @Test
    void anotherAccountsResourcesLookExactlyLikeMissingOnes() throws Exception {
        String category = category("내 것");
        String document = id(post(DOCUMENTS, document(category, "내 문서", "내용")));
        UUID stranger = UUID.randomUUID();
        String strangersCategory = id(send(stranger, "POST", CATEGORIES, Map.of("name", "남의 것")));
        String strangersDocument =
                id(send(stranger, "POST", DOCUMENTS, document(strangersCategory, "남의 문서", "내용")));

        for (String documentId : List.of(document, UUID.randomUUID().toString(), "not-a-uuid", "1-1-1-1-1")) {
            String path = DOCUMENTS + "/" + documentId;
            for (var response : List.of(send(stranger, "GET", path, null),
                    send(stranger, "GET", path + "/download", null),
                    send(stranger, "PATCH", path, Map.of("expectedVersion", 1, "title", "뺏기")),
                    send(stranger, "PATCH", path, Map.of("expectedVersion", 9, "categoryId", strangersCategory)),
                    send(stranger, "DELETE", path + "?expectedVersion=1", null),
                    send(stranger, "DELETE", path + "?expectedVersion=9", null))) {
                assertThat(response.statusCode()).isEqualTo(404);
                assertThat(response.body()).isEqualTo("{\"error\":\"DOCUMENT_NOT_FOUND\"}");
            }
        }
        for (String categoryId : List.of(category, UUID.randomUUID().toString())) {
            String path = CATEGORIES + "/" + categoryId;
            for (var response : List.of(send(stranger, "PATCH", path, Map.of("expectedVersion", 1, "name", "뺏기")),
                    send(stranger, "DELETE", path + "?expectedVersion=1", null),
                    send(stranger, "POST", DOCUMENTS, document(categoryId, "끼워 넣기", "")),
                    send(stranger, "PATCH", DOCUMENTS + "/" + strangersDocument,
                            Map.of("expectedVersion", 1, "categoryId", categoryId)))) {
                assertThat(response.statusCode()).isEqualTo(404);
                assertThat(response.body()).isEqualTo("{\"error\":\"CATEGORY_NOT_FOUND\"}");
            }
            assertThat(json(send(stranger, "GET", DOCUMENTS + "?categoryId=" + categoryId, null)).get("items").size())
                    .isZero();
        }
        assertThat(json(get(DOCUMENTS + "/" + document)).get("document").get("version").intValue()).isEqualTo(1);
    }

    @Test
    void accountNumbersInTheRequestAreNeverUsed() throws Exception {
        String category = category("내 것");
        post(DOCUMENTS, document(category, "내 문서", ""));
        UUID stranger = UUID.randomUUID();

        for (String name : List.of("ownerId", "accountId")) {
            assertError(send(stranger, "GET", DOCUMENTS + "?" + name + "=" + me, null), 400, "INVALID_REQUEST");
            assertError(send(stranger, "POST", CATEGORIES + "?" + name + "=" + me, Map.of("name", "가")), 400,
                    "INVALID_REQUEST");
            assertError(send(stranger, "POST", CATEGORIES, Map.of("name", "가", name, me.toString())), 400,
                    "INVALID_REQUEST");
            // 헤더는 브라우저와 중간 서버가 덧붙이므로 거부하지 않는다. 대신 아무 영향이 없어야 한다.
            var response = exchange(request(stranger, DOCUMENTS).header(name, me.toString())
                    .header("X-Account-Id", me.toString()).GET());
            assertThat(json(response).get("items").size()).isZero();
        }
    }

    @Test
    void everyRouteIsDeniedByDefault() throws Exception {
        String id = UUID.randomUUID().toString();
        Map<String, List<String>> routes = Map.of(
                "GET", List.of(CATEGORIES, DOCUMENTS, DOCUMENTS + "/" + id, DOCUMENTS + "/" + id + "/download", USAGE),
                "POST", List.of(CATEGORIES, DOCUMENTS),
                "PATCH", List.of(CATEGORIES + "/" + id, DOCUMENTS + "/" + id),
                "DELETE", List.of(CATEGORIES + "/" + id, DOCUMENTS + "/" + id));
        assertThat(routes.values().stream().mapToInt(List::size).sum()).isEqualTo(11);

        for (var entry : routes.entrySet()) {
            for (String path : entry.getValue()) {
                var publisher = HttpRequest.BodyPublishers.ofString("not json");
                var response = exchange(HttpRequest.newBuilder(uri(denying, path))
                        .header("Authorization", "Bearer " + me).method(entry.getKey(), publisher));
                assertError(response, 401, "UNAUTHENTICATED");
            }
        }
    }

    @Test
    void rejectsMissingAmbiguousAndUngrantedCallers() throws Exception {
        assertError(exchange(HttpRequest.newBuilder(uri(verifying, USAGE))), 401, "UNAUTHENTICATED");
        assertError(exchange(request(me, USAGE).header("Authorization", "Bearer " + UUID.randomUUID())), 401,
                "UNAUTHENTICATED");
        assertError(exchange(HttpRequest.newBuilder(uri(verifying, USAGE)).header("Authorization", "null-account")),
                401, "UNAUTHENTICATED");
        assertError(exchange(HttpRequest.newBuilder(uri(verifying, USAGE)).header("Authorization", "not-granted")),
                403, "DEV_AI_NOT_GRANTED");
    }

    @Test
    void sameKeyDoesNotCreateTwice() throws Exception {
        String category = category("가");
        var first = send(me, "POST", DOCUMENTS, document(category, "한 번", "내용"), "key-1");
        var again = send(me, "POST", DOCUMENTS, document(category, "한 번", "내용"), "key-1");
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(json(get(DOCUMENTS)).get("items").size()).isEqualTo(1);
        assertError(send(me, "POST", DOCUMENTS, document(category, "다른 글", "내용"), "key-1"), 409,
                "IDEMPOTENCY_KEY_REUSED");

        for (String key : new String[] {null, "", "한글", "a".repeat(129)}) {
            var builder = request(me, CATEGORIES).header("Content-Type", "application/json");
            if (key != null) {
                builder.header("Idempotency-Key", URLEncoder.encode(key, StandardCharsets.UTF_8));
            }
            assertInvalid(exchange(builder.POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"나\"}"))),
                    "Idempotency-Key");
        }
        assertInvalid(exchange(request(me, CATEGORIES).header("Content-Type", "application/json")
                .header("Idempotency-Key", "a").header("Idempotency-Key", "b")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"나\"}"))), "Idempotency-Key");
    }

    @Test
    void limitsAreDistinguished() throws Exception {
        String category = category("가");
        category("나");
        category("다");
        assertError(post(CATEGORIES, Map.of("name", "라")), 409, "CATEGORY_LIMIT_REACHED");
        assertError(patch(CATEGORIES + "/" + category, Map.of("name", "나", "expectedVersion", 1)), 409,
                "CATEGORY_NAME_CONFLICT");

        String big = "a".repeat(MAX_CONTENT);
        String id = id(post(DOCUMENTS, document(category, "1", big)));
        post(DOCUMENTS, document(category, "2", big));
        assertError(post(DOCUMENTS, document(category, "3", big)), 409, "STORAGE_QUOTA_EXCEEDED");
        assertThat(json(get(USAGE)).get("usedPercent").intValue()).isEqualTo(81);
        for (int i = 3; i <= 5; i++) {
            assertThat(post(DOCUMENTS, document(category, "" + i, "")).statusCode()).isEqualTo(201);
        }
        assertError(post(DOCUMENTS, document(category, "6", "")), 409, "DOCUMENT_LIMIT_REACHED");

        assertThat(delete(DOCUMENTS + "/" + id + "?expectedVersion=1").statusCode()).isEqualTo(204);
        assertThat(json(get(USAGE)).get("usedPercent").intValue()).isEqualTo(40);
    }

    @Test
    void contentIsMeasuredInBytesNotCharacters() throws Exception {
        String category = category("가");
        String fits = "가".repeat(MAX_CONTENT / 3) + "a";
        assertThat(fits.getBytes(StandardCharsets.UTF_8)).hasSize(MAX_CONTENT);
        assertThat(post(DOCUMENTS, document(category, "맞음", fits)).statusCode()).isEqualTo(201);
        assertError(post(DOCUMENTS, document(category, "넘음", fits + "a")), 413, "DOCUMENT_TOO_LARGE");

        // 허용 크기의 본문이 JSON에서 6배로 늘어도 받는다.
        String escaped = "{\"title\":\"늘어난 글\",\"categoryId\":\"" + category + "\",\"content\":\""
                + "\\u0001".repeat(MAX_CONTENT) + "\"}";
        assertThat(raw("POST", DOCUMENTS, escaped).statusCode()).isEqualTo(201);
    }

    @Test
    void oversizedRequestsAreRejectedBeforeParsing() throws Exception {
        // JSON이 아닌데도 크기 오류가 나면 해석하기 전에 거부한 것이다.
        String oversized = "x".repeat(JsonInput.MAX_BYTES + 1);
        assertError(raw("POST", DOCUMENTS, oversized), 413, "DOCUMENT_TOO_LARGE");
        assertError(raw("PATCH", DOCUMENTS + "/" + UUID.randomUUID(), oversized), 413, "DOCUMENT_TOO_LARGE");
        assertError(raw("POST", CATEGORIES, oversized), 400, "INVALID_REQUEST");

        // 길이를 알리지 않고 나눠 보내는 요청
        byte[] bytes = oversized.getBytes(StandardCharsets.UTF_8);
        assertError(exchange(request(me, DOCUMENTS).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes)))), 413,
                "DOCUMENT_TOO_LARGE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "[]", "\"가\"", "{", "{\"name\":\"가\"} {}", "{\"name\":\"가\",\"name\":\"나\"}",
            "{\"name\":\"가\",\"extra\":1}"
    })
    void malformedBodiesAreRejectedWithoutEchoingThem(String body) throws Exception {
        var response = raw("POST", CATEGORIES, body);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");
    }

    @Test
    void invalidValuesNameTheField() throws Exception {
        assertInvalid(raw("POST", CATEGORIES, "{}"), "name");
        assertInvalid(raw("POST", CATEGORIES, "{\"name\":null}"), "name");
        assertInvalid(raw("POST", CATEGORIES, "{\"name\":1}"), "name");
        assertInvalid(raw("POST", CATEGORIES, "{\"name\":\"\\ud800\"}"), "name");
        assertInvalid(post(CATEGORIES, Map.of("name", " ")), "name");
        assertInvalid(post(DOCUMENTS, document("1-1-1-1-1", "가", "")), "categoryId");
        assertInvalid(post(DOCUMENTS, document(UUID.randomUUID().toString(), "가\n나", "")), "title");

        String path = DOCUMENTS + "/" + UUID.randomUUID();
        assertInvalid(raw("PATCH", path, "{\"title\":\"가\"}"), "expectedVersion");
        for (String version : List.of("0", "-1", "1.5", "\"1\"", "null", "99999999999")) {
            assertInvalid(raw("PATCH", path, "{\"title\":\"가\",\"expectedVersion\":" + version + "}"),
                    "expectedVersion");
        }
        // null은 "바꾸지 않음"이 아니라 잘못된 값이다.
        assertInvalid(raw("PATCH", path, "{\"title\":\"가\",\"content\":null,\"expectedVersion\":1}"), "content");
        assertThat(raw("PATCH", path, "{\"expectedVersion\":1}").body()).isEqualTo("{\"error\":\"INVALID_REQUEST\"}");

        assertInvalid(delete(path), "expectedVersion");
        for (String version : List.of("", "0", "-1", "a", "99999999999", "1&expectedVersion=1")) {
            assertInvalid(delete(path + "?expectedVersion=" + version), "expectedVersion");
        }
        for (String limit : List.of("0", "51", "a")) {
            assertInvalid(get(DOCUMENTS + "?limit=" + limit), "limit");
        }
        assertInvalid(get(DOCUMENTS + "?q=%20"), "q");
        assertInvalid(get(DOCUMENTS + "?q=" + "a".repeat(101)), "q");
        assertInvalid(get(DOCUMENTS + "?categoryId=1-1-1-1-1"), "categoryId");
        assertError(get(USAGE + "?x=1"), 400, "INVALID_REQUEST");
    }

    @Test
    void onlyJsonBodiesAreRead() throws Exception {
        for (String type : List.of("text/plain", "application/x-www-form-urlencoded", "broken")) {
            assertError(exchange(request(me, CATEGORIES).header("Content-Type", type).header("Idempotency-Key", "k")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"가\"}"))), 400, "INVALID_REQUEST");
        }
        assertThat(exchange(request(me, CATEGORIES).header("Content-Type", "application/json; charset=UTF-8")
                .header("Idempotency-Key", "k").header("Accept", "text/html")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"가\"}"))).statusCode()).isEqualTo(201);
        assertError(exchange(request(me, DOCUMENTS).header("Content-Type", "application/json")
                .method("GET", HttpRequest.BodyPublishers.ofString("{\"ownerId\":\"" + me + "\"}"))), 400,
                "INVALID_REQUEST");
    }

    @Test
    void downloadKeepsTheOriginalAndCannotBeRenderedInline() throws Exception {
        String content = "<script>alert(1)</script>\r\n# 제목\n";
        String id = id(post(DOCUMENTS, document(category("가"), "../보고서: \"최종\"; a=b", content)));
        var response = get(DOCUMENTS + "/" + id + "/download");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(content);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("text/markdown;charset=UTF-8");
        assertThat(response.headers().firstValue("Content-Disposition")).hasValue(
                "attachment; filename=\"document.md\"; filename*=UTF-8''"
                        + encode("보고서   최종 ; a=b.md").replace("+", "%20"));
        assertCommonHeaders(response);
    }

    @Test
    void usageHasNoByteValues() throws Exception {
        assertThat(get(USAGE).body())
                .isEqualTo("{\"usedPercent\":0,\"state\":\"empty\",\"documentCount\":0,\"categoryCount\":0}");
    }

    @Test
    void closedAndFailingStoresAreDistinguished() throws Exception {
        category("가");
        MEMORY.close(new AccountId(me));
        assertError(post(CATEGORIES, Map.of("name", "나")), 403, "DOCUMENT_HUB_CLOSED");
        assertError(send(UNAVAILABLE, "GET", USAGE, null), 503, "TEMPORARILY_UNAVAILABLE");
        assertError(send(BROKEN, "GET", USAGE, null), 503, "TEMPORARILY_UNAVAILABLE");
    }

    /** 본문 형식도 틀린 요청이다. 입력을 읽기 전에 끝나야 400이 아니라 429와 503이 나온다. */
    @Test
    void limitedAndUncountedRequestsStopBeforeAnyWork() throws Exception {
        String id = "/" + UUID.randomUUID();
        Map<String, List<String>> routes = Map.of(
                "GET", List.of(CATEGORIES, DOCUMENTS, DOCUMENTS + id, DOCUMENTS + id + "/download", USAGE),
                "POST", List.of(CATEGORIES, DOCUMENTS),
                "PATCH", List.of(CATEGORIES + id, DOCUMENTS + id),
                "DELETE", List.of(CATEGORIES + id, DOCUMENTS + id));
        for (var route : routes.entrySet()) {
            for (String path : route.getValue()) {
                var limited = exchange(request(LIMITED, path + "?x=1").method(route.getKey(),
                        HttpRequest.BodyPublishers.noBody()));
                assertError(limited, 429, "RATE_LIMITED");
                assertThat(limited.headers().firstValue("Retry-After")).hasValue("37");
                var uncounted = exchange(request(UNCOUNTED, path + "?x=1").method(route.getKey(),
                        HttpRequest.BodyPublishers.noBody()));
                assertError(uncounted, 503, "TEMPORARILY_UNAVAILABLE");
                assertThat(uncounted.headers().firstValue("Retry-After")).isEmpty();

                RequestKind kind = route.getKey().equals("GET") ? RequestKind.READ : RequestKind.WEB_WRITE;
                assertThat(COUNTED.remove(LIMITED)).as(route.getKey() + " " + path).containsExactly(kind);
            }
        }
        assertThat(STORED).doesNotContain(LIMITED, UNCOUNTED);
    }

    @Test
    void requestsWithoutAnAccountAreNotCounted() throws Exception {
        int before = COUNTED.size();
        exchange(HttpRequest.newBuilder(uri(verifying, USAGE)).header("Authorization", "not-granted"));
        exchange(HttpRequest.newBuilder(uri(verifying, USAGE)).header("Authorization", "null-account"));
        exchange(HttpRequest.newBuilder(uri(denying, USAGE)).header("Authorization", "Bearer " + me));
        assertThat(COUNTED).hasSize(before).doesNotContainKey(me);
    }

    @Test
    void userTextNeverReachesErrorsOrLogs() throws Exception {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        root.addAppender(appender);
        List<HttpResponse<String>> failures = new ArrayList<>();
        try {
            String category = id(post(CATEGORIES, Map.of("name", SECRET)));
            String id = id(post(DOCUMENTS, document(category, SECRET, SECRET)));
            get(CATEGORIES);
            get(DOCUMENTS + "?q=" + encode(SECRET));
            get(DOCUMENTS + "/" + id);
            get(DOCUMENTS + "/" + id + "/download");
            failures.add(post(CATEGORIES, Map.of("name", SECRET)));
            failures.add(patch(DOCUMENTS + "/" + id, Map.of("expectedVersion", 9, "title", SECRET)));
            failures.add(raw("POST", DOCUMENTS, "{\"" + SECRET + "\":\"" + SECRET + "\"}"));
            failures.add(raw("POST", DOCUMENTS, "{\"title\":" + SECRET));
            failures.add(get(DOCUMENTS + "?cursor=" + encode(SECRET)));
            failures.add(get(DOCUMENTS + "?" + encode(SECRET) + "=1"));
        } finally {
            root.detachAppender(appender);
        }
        assertThat(failures).allSatisfy(response -> {
            assertThat(response.statusCode()).isBetween(400, 499);
            assertThat(response.body()).doesNotContain(SECRET);
        });
        // DEBUG까지 켠 상태다. 요청 기록이 실제로 잡혔는지도 확인한다.
        // DispatcherServlet의 DEBUG 기록만 뺀다. 주소 전체를 적어 검색어가 남으며 컨트롤러가 막을 수 없다.
        List<String> messages = appender.list.stream()
                .filter(event -> event.getLevel().isGreaterOrEqual(Level.INFO)
                        || !event.getLoggerName().equals(DispatcherServlet.class.getName()))
                .map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).anyMatch(message -> message.contains("DocumentHubController#createDocument"));
        assertThat(messages).noneMatch(message -> message.contains(SECRET) || message.contains(encode(SECRET)));
    }

    @Test
    void unexpectedFailureLogsOnlyTheTypeAndPlace() throws Exception {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(DocumentHubController.class);
        logger.addAppender(appender);
        try {
            send(BROKEN, "GET", USAGE, null);
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains("IllegalStateException").doesNotContain(SECRET);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    // --- 도우미 ---

    private String category(String name) throws Exception {
        var response = post(CATEGORIES, Map.of("name", name));
        assertThat(response.statusCode()).isEqualTo(201);
        return id(response);
    }

    private static Map<String, Object> document(String categoryId, String title, String content) {
        return Map.of("title", title, "categoryId", categoryId, "content", content);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(me, "GET", path, null);
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        return send(me, "POST", path, body);
    }

    private HttpResponse<String> patch(String path, Map<String, Object> body) throws Exception {
        return send(me, "PATCH", path, body);
    }

    private HttpResponse<String> delete(String path) throws Exception {
        return send(me, "DELETE", path, null);
    }

    private HttpResponse<String> raw(String method, String path, String body) throws Exception {
        return exchange(request(me, path).header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method(method, HttpRequest.BodyPublishers.ofString(body)));
    }

    private static HttpResponse<String> send(UUID account, String method, String path, Map<String, Object> body)
            throws Exception {
        return send(account, method, path, body, UUID.randomUUID().toString());
    }

    private static HttpResponse<String> send(UUID account, String method, String path, Map<String, Object> body,
                                             String key) throws Exception {
        var builder = request(account, path);
        if (body == null) {
            return exchange(builder.method(method, HttpRequest.BodyPublishers.noBody()));
        }
        return exchange(builder.header("Content-Type", "application/json").header("Idempotency-Key", key)
                .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    private static HttpRequest.Builder request(UUID account, String path) {
        return HttpRequest.newBuilder(uri(verifying, path)).header("Authorization", "Bearer " + account);
    }

    private static HttpResponse<String> exchange(HttpRequest.Builder builder)
            throws IOException, InterruptedException {
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static URI uri(ConfigurableApplicationContext server, String path) {
        return URI.create("http://localhost:" + server.getEnvironment().getProperty("local.server.port") + path);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static JsonNode json(HttpResponse<String> response) {
        assertCommonHeaders(response);
        return JSON.readTree(response.body());
    }

    private static String id(HttpResponse<String> response) {
        return json(response).get("id").stringValue();
    }

    private static List<String> keys(JsonNode node) {
        return List.copyOf(node.propertyNames());
    }

    private static void assertCommonHeaders(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.body()).isEqualTo("{\"error\":\"" + code + "\"}");
        assertThat(response.statusCode()).isEqualTo(status);
        assertCommonHeaders(response);
    }

    private static void assertInvalid(HttpResponse<String> response, String field) {
        assertThat(response.statusCode()).isEqualTo(400);
        Map<String, String> body = new HashMap<>();
        json(response).properties().forEach(entry -> body.put(entry.getKey(), entry.getValue().stringValue()));
        assertThat(body).isEqualTo(Map.of("error", "INVALID_REQUEST", "field", field));
    }

    // --- 시험용 서버 ---

    /** "Bearer 계정번호"를 그대로 믿는다. 시험 전용이다. */
    @EnableAutoConfiguration
    static class VerifyingServer {

        @Bean
        DocumentHubController controller() {
            return new DocumentHubController(VerifyingServer::verify, LIMITER, categories(),
                    documents(), new SearchService(STORE), new UsageService(STORE, LIMITS));
        }

        private static AccountId verify(String authorization) {
            if (authorization == null) {
                throw new AccountRejectedException(AccountRejectedException.Reason.UNAUTHENTICATED);
            }
            return switch (authorization) {
                case "null-account" -> null;
                case "not-granted" ->
                        throw new AccountRejectedException(AccountRejectedException.Reason.DEV_AI_NOT_GRANTED);
                default -> new AccountId(UUID.fromString(authorization.substring("Bearer ".length())));
            };
        }
    }

    /** 계정 확인을 정하지 않은 상태. */
    @EnableAutoConfiguration
    static class DefaultServer {

        @Bean
        DocumentHubController controller() {
            return new DocumentHubController(LIMITER, categories(), documents(), new SearchService(STORE),
                    new UsageService(STORE, LIMITS));
        }
    }

    private static final RequestLimiter LIMITER = (account, kind) -> {
        COUNTED.computeIfAbsent(account.value(), ignored -> new CopyOnWriteArrayList<>()).add(kind);
        if (account.value().equals(LIMITED)) {
            throw new RequestLimitExceededException(37);
        }
        if (account.value().equals(UNCOUNTED)) {
            throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
        }
    };

    private static final DocumentHubStore STORE = (DocumentHubStore) Proxy.newProxyInstance(
            DocumentHubStore.class.getClassLoader(), new Class<?>[] {DocumentHubStore.class},
            (proxy, method, arguments) -> {
                if (arguments[0] instanceof AccountId account) {
                    STORED.add(account.value());
                    if (account.value().equals(UNAVAILABLE)) {
                        throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
                    }
                    if (account.value().equals(BROKEN)) {
                        throw new IllegalStateException(SECRET);
                    }
                }
                try {
                    return method.invoke(MEMORY, arguments);
                } catch (InvocationTargetException exception) {
                    throw exception.getCause();
                }
            });

    private static CategoryService categories() {
        return new CategoryService(STORE, UUID::randomUUID, Clock.systemUTC(), LIMITS);
    }

    private static DocumentService documents() {
        return new DocumentService(STORE, UUID::randomUUID, Clock.systemUTC(), LIMITS);
    }
}
