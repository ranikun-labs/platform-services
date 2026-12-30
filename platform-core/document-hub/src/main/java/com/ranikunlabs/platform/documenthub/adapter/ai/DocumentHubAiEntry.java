package com.ranikunlabs.platform.documenthub.adapter.ai;

import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.CategoryListResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.CategoryResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.DocumentListResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.DocumentResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.DocumentSummaryResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.DocumentHubResponses.UsageResponse;
import com.ranikunlabs.platform.documenthub.adapter.json.JsonInput;
import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.ByteCounter;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * MCP 서버가 부르는 입구(문서 허브 계약 §9.2). <b>아직 어떤 앱에도 등록하지 않았다.</b>
 *
 * <p>조회·생성 여섯 동작에 더해 고치기({@code document.update})와 지우기({@code document.delete})를 안다.
 * 이동 등 나머지는 모르는 동작과 똑같이 거부한다. 고치기·지우기는 해당 권한({@code documents:update},
 * {@code documents:delete})이 있는 연결에서만 실행되고, 없으면 {@code RECONNECT_REQUIRED}다.
 * 답은 {@code {"ok":true,"result":…}} 또는 {@code {"ok":false,"error":…}}이고, 업무 오류를 예외로 던지지 않는다.
 */
public final class DocumentHubAiEntry {

    private static final Logger log = LoggerFactory.getLogger(DocumentHubAiEntry.class);

    /** 별칭은 설정으로 바꿀 수 없다. 별칭이 없거나 버전 번호로 부른 호출도 맞지 않는다. */
    private static final Pattern MCP_ALIAS_ARN = Pattern.compile(
            "arn:aws[a-z-]*:lambda:[a-z0-9-]+:[0-9]{12}:function:[A-Za-z0-9_-]{1,64}:mcp");
    private static final int CONTRACT_VERSION = 1;
    /**
     * 전체 교체({@code content})는 현재 글이 이 길이 이하일 때만 한다. 이 길이를 넘는 글은 MCP가 한 번에 다 읽을 수 없어
     * 일부만 보고 덮어쓰는 일을 막는다. 부분 수정({@code oldText}/{@code newText})은 제한하지 않는다.
     */
    static final int MAX_REPLACE_CODE_POINTS = 20_000;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RequestLimiter limiter;
    private final Map<String, Operation> operations;

    /**
     * @param editsEnabled 고치기·지우기를 연다. false면 두 동작은 모르는 동작과 똑같이 {@code INVALID_REQUEST}다
     *                     (설정 판정: 네 한도가 모두 없을 때. 계약 §5, 2026-12-28 Owner 확정).
     */
    public DocumentHubAiEntry(RequestLimiter limiter, CategoryService categories, DocumentService documents,
                              SearchService search, UsageService usage, boolean editsEnabled) {
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        Objects.requireNonNull(categories, "categories");
        Objects.requireNonNull(documents, "documents");
        Objects.requireNonNull(search, "search");
        Objects.requireNonNull(usage, "usage");
        var table = new HashMap<String, Operation>(Map.of(
                "category.list", read(Set.of(), Set.of(), (account, body) ->
                        CategoryListResponse.from(categories.list(account))),
                "document.search", read(Set.of(), Set.of("q", "categoryId", "limit", "cursor"), (account, body) ->
                        DocumentListResponse.from(search.search(account, new SearchService.Query(
                                body.categoryId("categoryId"), body.text("q"),
                                body.has("limit") ? body.integer("limit") : null, body.text("cursor"))))),
                "document.get", read(Set.of("documentId"), Set.of(), (account, body) ->
                        DocumentResponse.from(documents.get(account, documentId(body)))),
                "usage.get", read(Set.of(), Set.of(), (account, body) -> UsageResponse.from(usage.get(account))),
                "category.create", create(Set.of("name"), (account, body, requestId) -> {
                    var created = categories.create(account, body.text("name"), requestId);
                    return Map.of("category", CategoryResponse.from(created.value()), "replayed", created.replayed());
                }),
                "document.create", create(Set.of("title", "categoryId", "content"), (account, body, requestId) -> {
                    var created = documents.create(account, new DocumentService.NewDocument(body.text("title"),
                            body.categoryId("categoryId"), body.text("content"), DocumentSource.MCP), requestId);
                    return Map.of("document", DocumentSummaryResponse.from(created.value()),
                            "replayed", created.replayed());
                })));
        if (editsEnabled) {
            table.put("document.update", mutate("documents:update", RequestKind.AI_UPDATE,
                    Set.of("documentId", "expectedVersion"),
                    Set.of("title", "categoryId", "content", "oldText", "newText"),
                    (account, body) -> updateDocument(documents, account, body)));
            table.put("document.delete", mutate("documents:delete", RequestKind.AI_DELETE,
                    Set.of("documentId", "expectedVersion", "expectedTitle"), Set.of(),
                    (account, body) -> deleteDocument(documents, account, body)));
        }
        this.operations = Map.copyOf(table);
    }

    /**
     * 고치기. 현재 글을 읽어 판을 확인하고, 부분 수정이면 한 번만 나오는 {@code oldText}를 바꾼 전체 글을
     * 같은 {@code expectedVersion}으로 저장소에 보낸다. 그 사이 글이 바뀌었으면 저장소가 {@code VERSION_CONFLICT}로 거부한다.
     * 저장 로직은 {@link DocumentService#update}가 맡는다.
     */
    private static Object updateDocument(DocumentService documents, AccountId account, JsonInput body) {
        DocumentId id = documentId(body);
        int expectedVersion = expectedVersion(body);
        String title = body.text("title");
        CategoryId categoryId = body.categoryId("categoryId");
        String content = body.text("content");
        String oldText = body.text("oldText");
        String newText = body.text("newText");
        boolean partial = oldText != null || newText != null;
        if (partial && content != null) {
            throw invalid();
        }
        if (oldText != null && newText == null) {
            throw DocumentHubException.invalid("newText");
        }
        if (newText != null && oldText == null) {
            throw DocumentHubException.invalid("oldText");
        }
        if (title == null && categoryId == null && content == null && !partial) {
            throw invalid();
        }
        documents.requireWritable(account);
        var current = documents.get(account, id);
        current.document().requireVersion(expectedVersion);
        String nextContent = content;
        if (partial) {
            nextContent = replaceOnce(current.content(), oldText, newText);
        } else if (content != null && current.content().codePointCount(0, current.content().length())
                > MAX_REPLACE_CODE_POINTS) {
            throw DocumentHubException.invalid("content");
        }
        var updated = documents.update(account, id,
                new DocumentService.DocumentEdit(title, categoryId, nextContent), expectedVersion);
        return Map.of("document", DocumentSummaryResponse.from(updated));
    }

    /**
     * 지우기. 제목까지 맞아야 지운다. 번호만 맞고 제목이 다르면 엉뚱한 글일 수 있으므로 거부한다.
     * 지우기 자체는 {@link DocumentService#delete}가 같은 {@code expectedVersion}으로 한다.
     */
    private static Object deleteDocument(DocumentService documents, AccountId account, JsonInput body) {
        DocumentId id = documentId(body);
        int expectedVersion = expectedVersion(body);
        String expectedTitle = body.text("expectedTitle");
        documents.requireWritable(account);
        var current = documents.get(account, id);
        current.document().requireVersion(expectedVersion);
        if (!current.document().title().value().equals(expectedTitle)) {
            throw DocumentHubException.invalid("expectedTitle");
        }
        documents.delete(account, id, expectedVersion);
        return Map.of("documentId", id.value().toString(), "deleted", true);
    }

    /**
     * 바꿀 글자 묶음이 정확히 한 번 나올 때만 바꾼다. 겹쳐 나오는 경우도 두 번으로 센다. 빈 {@code oldText}는
     * 어디에나 맞아 한 번이 될 수 없으므로 거부한다. 짝이 없는 대리 문자는 저장할 수 없어 거부한다.
     */
    static String replaceOnce(String text, String oldText, String newText) {
        ByteCounter.utf8Bytes(oldText, "oldText");
        ByteCounter.utf8Bytes(newText, "newText");
        if (oldText.isEmpty()) {
            throw DocumentHubException.invalid("oldText");
        }
        int first = text.indexOf(oldText);
        if (first < 0 || text.indexOf(oldText, first + 1) >= 0) {
            throw DocumentHubException.invalid("oldText");
        }
        return text.substring(0, first) + newText + text.substring(first + oldText.length());
    }

    private static int expectedVersion(JsonInput body) {
        int version = body.integer("expectedVersion");
        if (version < 1) {
            throw DocumentHubException.invalid("expectedVersion");
        }
        return version;
    }

    /** @param invokedFunctionArn 요청 내용이 아니라 Lambda 실행 정보에서 읽은, 호출된 함수의 ARN */
    public static boolean isMcpAlias(String invokedFunctionArn) {
        return invokedFunctionArn != null && MCP_ALIAS_ARN.matcher(invokedFunctionArn).matches();
    }

    /**
     * 요청 하나에 답 하나를 쓴다. {@code mcp} 별칭으로 온 호출이 아니면 요청을 읽지 않고 거부한다.
     *
     * @throws IOException 요청을 읽거나 답을 쓰지 못했을 때. 부르는 쪽은 결과를 모르는 것으로 다룬다.
     */
    public void answer(String invokedFunctionArn, InputStream request, OutputStream response) throws IOException {
        response.write(isMcpAlias(invokedFunctionArn)
                ? reply(request.readNBytes(JsonInput.MAX_BYTES + 1)) : failure(invalid()));
    }

    private byte[] reply(byte[] request) {
        try {
            // 답을 모두 만든 뒤에 쓴다. 만들다 실패하면 성공이라고 하지 않는다.
            return JSON.writeValueAsBytes(Map.of("ok", true, "result", handle(request)));
        } catch (DocumentHubException exception) {
            return failure(exception);
        } catch (RequestLimitExceededException exception) {
            return failure("RATE_LIMITED", Map.of("retryAfterSeconds", exception.retryAfterSeconds()));
        } catch (ReconnectRequiredException exception) {
            return failure("RECONNECT_REQUIRED", Map.of());
        } catch (RuntimeException exception) {
            // 저장됐는지 알 수 없다. 예외 메시지에는 제목이나 본문이 섞일 수 있어 종류와 위치만 적는다.
            StackTraceElement[] stack = exception.getStackTrace();
            log.error("Document hub AI request failed unexpectedly: type={}, at={}", exception.getClass().getName(),
                    stack.length == 0 ? "unknown" : stack[0]);
            return failure(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE.name(), Map.of());
        }
    }

    private Object handle(byte[] bytes) {
        Request request = readRequest(bytes);
        if (!List.of(request.scope().split(" ")).contains(request.operation().scope())) {
            throw new ReconnectRequiredException();
        }
        // 웹과 같이 계정이 정해진 뒤, 입력을 읽기 전에 센다. 형식이 틀린 요청도 한 번이다.
        limiter.acquire(request.account(), request.operation().kind());
        return request.operation().run(request.account(), request.envelope());
    }

    /** 겉봉투의 문제는 이용자가 고칠 수 없으므로 항목 이름을 알리지 않는다. */
    private Request readRequest(byte[] bytes) {
        if (bytes.length > JsonInput.MAX_BYTES) {
            throw invalid();
        }
        try {
            JsonInput envelope = JsonInput.parse(bytes, Set.of("contractVersion", "operation", "caller", "body"),
                    Set.of("requestId"));
            Operation operation = operations.get(envelope.text("operation"));
            if (envelope.integer("contractVersion") != CONTRACT_VERSION || operation == null) {
                throw invalid();
            }
            JsonInput caller = envelope.object("caller", Set.of("accountId", "scope"), Set.of("clientId", "grantId"));
            caller.text("clientId");
            caller.text("grantId");
            // 신뢰 조건: mcp 별칭은 IAM으로 MCP 서버만 부를 수 있고, 그 서버가 토큰을 확인해 이 계정과 권한을 채운다.
            AccountId account = new AccountId(JsonInput.uuid(caller.text("accountId"))
                    .orElseThrow(DocumentHubAiEntry::invalid));
            return new Request(operation, account, caller.text("scope"), envelope);
        } catch (DocumentHubException exception) {
            throw invalid();
        }
    }

    private static DocumentId documentId(JsonInput body) {
        return new DocumentId(JsonInput.uuid(body.text("documentId"))
                .orElseThrow(() -> DocumentHubException.invalid("documentId")));
    }

    private static byte[] failure(DocumentHubException exception) {
        return failure(exception.code().name(), exception.field()
                .map(field -> Map.<String, Object>of("field", contractFieldName(field))).orElse(Map.of()));
    }

    private static byte[] failure(String code, Map<String, Object> details) {
        Map<String, Object> reply = new TreeMap<>(details);
        reply.put("ok", false);
        reply.put("error", code);
        return JSON.writeValueAsBytes(reply);
    }

    /** 서비스가 쓰는 항목 이름을 이 요청의 이름으로 바꾼다. */
    private static String contractFieldName(String field) {
        return switch (field) {
            case "query" -> "q";
            case "idempotencyKey" -> "requestId";
            default -> field;
        };
    }

    private static DocumentHubException invalid() {
        return new DocumentHubException(DocumentHubErrorCode.INVALID_REQUEST);
    }

    private static Operation read(Set<String> required, Set<String> optional, Read action) {
        return new Operation("documents:read", RequestKind.READ, (account, envelope) -> {
            if (envelope.has("requestId")) {
                throw invalid();
            }
            return action.run(account, envelope.object("body", required, optional));
        });
    }

    /**
     * 고치기·지우기. 멱등 키를 받지 않는다. 같은 요청을 다시 보내면 {@code expectedVersion}이 맞지 않아 거부된다.
     * 이 연결에 해당 권한이 없으면 {@code RECONNECT_REQUIRED}다.
     */
    private static Operation mutate(String scope, RequestKind kind, Set<String> required, Set<String> optional,
                                    Read action) {
        return new Operation(scope, kind, (account, envelope) -> {
            if (envelope.has("requestId")) {
                throw invalid();
            }
            return action.run(account, envelope.object("body", required, optional));
        });
    }

    /** 멱등 키가 없거나 형식이 틀리면 서비스가 거부한다. */
    private static Operation create(Set<String> required, Create action) {
        return new Operation("documents:create", RequestKind.AI_CREATE, (account, envelope) ->
                action.run(account, envelope.object("body", required, Set.of()), envelope.text("requestId")));
    }

    private interface Read {
        Object run(AccountId account, JsonInput body);
    }

    private interface Create {
        Object run(AccountId account, JsonInput body, String requestId);
    }

    /** @param action 두 번째 값은 요청 전체다. */
    private record Operation(String scope, RequestKind kind, Read action) {
        Object run(AccountId account, JsonInput envelope) {
            return action.run(account, envelope);
        }
    }

    private record Request(Operation operation, AccountId account, String scope, JsonInput envelope) {
        @Override
        public String toString() {
            return "Request[redacted]";
        }
    }

    /** 이 연결에 동작에 필요한 문서 권한이 없다. */
    private static final class ReconnectRequiredException extends RuntimeException {
    }
}
