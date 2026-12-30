package com.ranikunlabs.platform.documenthub.adapter.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.documenthub.adapter.ai.DocumentHubAiEntry;
import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.InMemoryDocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.PausedWritesStore;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 쓰기 중단 경계(계약 §12.1). 같은 저장소를 두 서버가 나눠 쓴다. 쓰기를 켠 서버가 데이터를 만들고, 중단한 서버가 쓰기를 거부한다.
 * 다시 켜는 것은 켠 서버로 보내는 것이다(설정은 기동 때 읽으므로 실제로는 재기동과 같다).
 */
class DocumentHubPausedHttpTest {

    private static final String BASE = DocumentHubController.BASE;
    private static final String CATEGORIES = BASE + "/categories";
    private static final String DOCUMENTS = BASE + "/documents";
    private static final String USAGE = BASE + "/usage";
    private static final DocumentHubLimits LIMITS = DocumentHubLimits.APPROVED_CEILING;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String AI_ARN =
            "arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:mcp";
    /** 요청 횟수 한도를 넘은 계정. 형식 오류 시험보다 앞에서 막혀야 한다. */
    private static final UUID LIMITED = UUID.randomUUID();
    private static final InMemoryDocumentHubStore MEMORY = new InMemoryDocumentHubStore();

    private static final RequestLimiter LIMITER = (account, kind) -> {
        if (account.value().equals(LIMITED)) {
            throw new RequestLimitExceededException(37);
        }
    };

    private static ConfigurableApplicationContext serving;
    private static ConfigurableApplicationContext paused;

    private final UUID me = UUID.randomUUID();

    @BeforeAll
    static void start() {
        serving = SpringApplication.run(ServingServer.class, "--server.port=0", "--logging.level.root=OFF");
        paused = SpringApplication.run(PausedServer.class, "--server.port=0", "--logging.level.root=OFF");
    }

    @AfterAll
    static void stop() {
        serving.close();
        paused.close();
    }

    @Test
    void everyWebWriteIsRefusedWith503AndNoRetryAfterWhilePaused() throws Exception {
        String category = id(send(serving, me, "POST", CATEGORIES, Map.of("name", "메모")));
        String document = id(send(serving, me, "POST", DOCUMENTS, document(category, "글", "본문")));

        assertPausedError(send(paused, me, "POST", CATEGORIES, Map.of("name", "새것")));
        assertPausedError(send(paused, me, "PATCH", CATEGORIES + "/" + category,
                Map.of("name", "바뀜", "expectedVersion", 1)));
        assertPausedError(send(paused, me, "DELETE", CATEGORIES + "/" + category + "?expectedVersion=1", null));
        assertPausedError(send(paused, me, "POST", DOCUMENTS, document(category, "새 글", "본문")));
        assertPausedError(send(paused, me, "POST", DOCUMENTS, Map.of("title", "기본", "content", "")));
        assertPausedError(send(paused, me, "PATCH", DOCUMENTS + "/" + document,
                Map.of("title", "고침", "expectedVersion", 1)));
        assertPausedError(send(paused, me, "DELETE", DOCUMENTS + "/" + document + "?expectedVersion=1", null));
    }

    @Test
    void readsAndDownloadsStayAvailableWhilePaused() throws Exception {
        String category = id(send(serving, me, "POST", CATEGORIES, Map.of("name", "읽기")));
        String document = id(send(serving, me, "POST", DOCUMENTS, document(category, "읽을 글", "내용")));

        assertThat(send(paused, me, "GET", CATEGORIES, null).statusCode()).isEqualTo(200);
        assertThat(send(paused, me, "GET", DOCUMENTS, null).statusCode()).isEqualTo(200);
        assertThat(send(paused, me, "GET", DOCUMENTS + "/" + document, null).statusCode()).isEqualTo(200);
        assertThat(send(paused, me, "GET", DOCUMENTS + "/" + document + "/download", null).body()).isEqualTo("내용");
        assertThat(send(paused, me, "GET", USAGE, null).statusCode()).isEqualTo(200);
    }

    /** 중단 중에 거부된 키는 저장되지 않았으므로, 다시 켠 뒤 같은 키로 보내면 한 번 저장된다. */
    @Test
    void aKeyRefusedWhilePausedIsSavedOnceAfterResume() throws Exception {
        String category = id(send(serving, me, "POST", CATEGORIES, Map.of("name", "재개")));
        String key = "refused-" + UUID.randomUUID();

        assertThat(send(paused, me, "POST", DOCUMENTS, document(category, "재개 글", "본문"), key).statusCode())
                .isEqualTo(503);
        HttpResponse<String> after = send(serving, me, "POST", DOCUMENTS, document(category, "재개 글", "본문"), key);
        assertThat(after.statusCode()).isEqualTo(201);
        // 다시 보내면 방금 만든 문서가 돌아온다(재전송).
        assertThat(id(send(serving, me, "POST", DOCUMENTS, document(category, "재개 글", "본문"), key)))
                .isEqualTo(id(after));
        assertThat(usedDocuments(me)).isEqualTo(1);
    }

    /** 중단 전에 성공한 키의 재전송은 중단 중에 WRITES_PAUSED이고, 다시 켜면 앞선 결과를 돌려준다. */
    @Test
    void aReplayOfAnEarlierSuccessIsRefusedWhilePausedAndReturnsItAfterResume() throws Exception {
        String category = id(send(serving, me, "POST", CATEGORIES, Map.of("name", "재전송")));
        String key = "earlier-" + UUID.randomUUID();
        String first = id(send(serving, me, "POST", DOCUMENTS, document(category, "처음", "본문"), key));

        assertPausedError(send(paused, me, "POST", DOCUMENTS, document(category, "처음", "본문"), key));
        assertThat(id(send(serving, me, "POST", DOCUMENTS, document(category, "처음", "본문"), key))).isEqualTo(first);
    }

    /** 판정 순서: 인증 → 호출 횟수 → 입력 형식 → 쓰기 중단. 앞선 단계의 오류가 쓰기 중단보다 먼저다. */
    @Test
    void authenticationLimitAndFormatErrorsComeBeforeThePause() throws Exception {
        assertThat(send(paused, null, "POST", CATEGORIES, Map.of("name", "x")).statusCode()).isEqualTo(401);
        assertThat(send(paused, LIMITED, "POST", CATEGORIES, Map.of("name", "x")).statusCode()).isEqualTo(429);
        // 오류 항목의 순서는 정해져 있지 않으므로 값으로 비교한다.
        JsonNode invalid = JSON.readTree(send(paused, me, "POST", DOCUMENTS,
                Map.of("title", "형식", "categoryId", "잘못된 번호", "content", "")).body());
        assertThat(invalid.get("error").stringValue()).isEqualTo("INVALID_REQUEST");
        assertThat(invalid.get("field").stringValue()).isEqualTo("categoryId");
    }

    /** MCP 생성 두 종류의 답은 실패 봉투 형식이다. 쓰기 중단이 정상 거부로 보이고 장애로 뭉개지지 않는다. */
    @Test
    void aiCreatesAnswerWritesPausedInTheExistingEnvelope() throws IOException {
        var account = UUID.randomUUID();
        var entry = aiEntry(MEMORY);
        String category = "{\"contractVersion\":1,\"operation\":\"category.create\",\"caller\":{\"accountId\":\""
                + account + "\",\"scope\":\"documents:create\"},\"requestId\":\"c-1\",\"body\":{\"name\":\"AI\"}}";
        String document = aiDocument(account, "\"categoryId\":\"" + UUID.randomUUID() + "\",");

        assertThat(ai(entry, category)).isEqualTo("{\"error\":\"WRITES_PAUSED\",\"ok\":false}");
        assertThat(ai(entry, document)).isEqualTo("{\"error\":\"WRITES_PAUSED\",\"ok\":false}");
        assertThat(ai(entry, aiDocument(account, ""))).isEqualTo("{\"error\":\"INVALID_REQUEST\",\"field\":\"categoryId\",\"ok\":false}");
    }

    /** 없는 글, 틀린 버전, 틀린 제목, 닫힌 계정은 모두 중단 답이다. 글을 읽기 전에 중단을 먼저 본다(계약 §4.7, §12.1). */
    @Test
    void updatesAndDeletesAnswerWritesPausedBeforeAnyDocumentCheck() throws IOException {
        var account = UUID.randomUUID();
        var entry = aiEntry(MEMORY);
        String missing = UUID.randomUUID().toString();
        String pausedEnvelope = "{\"error\":\"WRITES_PAUSED\",\"ok\":false}";
        for (int round = 0; round < 2; round++) {
            assertThat(ai(entry, aiMutation("document.update", "documents:update", account,
                    "{\"documentId\":\"" + missing + "\",\"expectedVersion\":9,\"content\":\"x\"}")))
                    .isEqualTo(pausedEnvelope);
            assertThat(ai(entry, aiMutation("document.delete", "documents:delete", account,
                    "{\"documentId\":\"" + missing + "\",\"expectedVersion\":9,\"expectedTitle\":\"틀린 제목\"}")))
                    .isEqualTo(pausedEnvelope);
            MEMORY.close(new AccountId(account));
        }
    }

    // --- 도우미 ---

    private static String aiMutation(String operation, String scope, UUID account, String body) {
        return "{\"contractVersion\":1,\"operation\":\"" + operation + "\",\"caller\":{\"accountId\":\""
                + account + "\",\"scope\":\"" + scope + "\"},\"body\":" + body + "}";
    }

    private static String aiDocument(UUID account, String categoryPart) {
        return "{\"contractVersion\":1,\"operation\":\"document.create\",\"caller\":{\"accountId\":\""
                + account + "\",\"scope\":\"documents:create\"},\"requestId\":\"d-1\",\"body\":{\"title\":\"t\","
                + categoryPart + "\"content\":\"c\"}}";
    }

    private static DocumentHubAiEntry aiEntry(InMemoryDocumentHubStore memory) {
        var store = new PausedWritesStore(memory);
        return new DocumentHubAiEntry(LIMITER,
                new CategoryService(store, UUID::randomUUID, Clock.systemUTC(), LIMITS),
                new DocumentService(store, UUID::randomUUID, Clock.systemUTC(), LIMITS),
                new SearchService(store), new UsageService(store, LIMITS), true);
    }

    private static String ai(DocumentHubAiEntry entry, String request) throws IOException {
        var out = new ByteArrayOutputStream();
        entry.answer(AI_ARN, new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), out);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int usedDocuments(UUID account) {
        return MEMORY.findDocuments(new AccountId(account)).size();
    }

    private static void assertPausedError(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"error\":\"WRITES_PAUSED\"}");
        assertThat(response.headers().firstValue("Retry-After")).isEmpty();
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    }

    private static Map<String, Object> document(String categoryId, String title, String content) {
        return Map.of("title", title, "categoryId", categoryId, "content", content);
    }

    private static HttpResponse<String> send(ConfigurableApplicationContext server, UUID account, String method,
                                             String path, Map<String, ?> body) throws Exception {
        return send(server, account, method, path, body, UUID.randomUUID().toString());
    }

    private static HttpResponse<String> send(ConfigurableApplicationContext server, UUID account, String method,
                                             String path, Map<String, ?> body, String key) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:"
                + server.getEnvironment().getProperty("local.server.port") + path));
        if (account != null) {
            builder.header("Authorization", "Bearer " + account);
        }
        builder.header("Idempotency-Key", key);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String id(HttpResponse<String> response) {
        JsonNode node = JSON.readTree(response.body());
        return node.get("id").stringValue();
    }

    /** 쓰기를 켠 서버. */
    @EnableAutoConfiguration
    static class ServingServer {

        @Bean
        DocumentHubController controller() {
            return controllerOver(MEMORY);
        }
    }

    /** 쓰기를 중단한 서버. 같은 저장소 앞에 감싸개를 둔다. */
    @EnableAutoConfiguration
    static class PausedServer {

        @Bean
        DocumentHubController controller() {
            return controllerOver(new PausedWritesStore(MEMORY));
        }
    }

    private static DocumentHubController controllerOver(DocumentHubStore store) {
        return new DocumentHubController(VERIFY, LIMITER,
                new CategoryService(store, UUID::randomUUID, Clock.systemUTC(), LIMITS),
                new DocumentService(store, UUID::randomUUID, Clock.systemUTC(), LIMITS),
                new SearchService(store), new UsageService(store, LIMITS));
    }

    private static final CurrentAccount VERIFY = authorization -> {
        if (authorization == null) {
            throw new AccountRejectedException(AccountRejectedException.Reason.UNAUTHENTICATED);
        }
        return new AccountId(UUID.fromString(authorization.substring("Bearer ".length())));
    };
}
