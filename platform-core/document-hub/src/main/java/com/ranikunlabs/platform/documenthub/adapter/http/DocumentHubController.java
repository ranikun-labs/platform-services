package com.ranikunlabs.platform.documenthub.adapter.http;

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
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;
import com.ranikunlabs.platform.documenthub.domain.DocumentSource;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 문서 허브 웹 진입. <b>아직 어떤 앱에도 등록하지 않았다.</b>
 *
 * <p>모든 요청은 계정 확인이 먼저다. 확인되지 않은 요청의 본문은 읽지 않는다.
 * 본문을 Spring의 자동 변환에 맡기지 않는 이유는 크기 제한과 모르는 항목 거부가 앱 설정에 따라 풀리지 않게 하기 위해서다.
 *
 * <p>연결할 때 지킬 것: 검색어는 주소에 들어오고 예외 메시지에는 사용자 글이 섞일 수 있다. Spring 웹의 DEBUG 로그와 주소 전체를
 * 남기는 접근 로그를 켜지 않는다.
 */
@RestController
public class DocumentHubController {

    public static final String BASE = "/api/v1/document-hub";

    private static final Logger log = LoggerFactory.getLogger(DocumentHubController.class);
    private static final String CATEGORY = BASE + "/categories/{categoryId}";
    private static final String DOCUMENT = BASE + "/documents/{documentId}";
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final MediaType MARKDOWN = new MediaType("text", "markdown", StandardCharsets.UTF_8);

    private final CurrentAccount currentAccount;
    private final RequestLimiter limiter;
    private final CategoryService categories;
    private final DocumentService documents;
    private final SearchService search;
    private final UsageService usage;

    /** 계정 확인을 정하지 않으면 모든 요청을 거부한다. */
    public DocumentHubController(RequestLimiter limiter, CategoryService categories, DocumentService documents,
                                 SearchService search, UsageService usage) {
        this(CurrentAccount.DENY_ALL, limiter, categories, documents, search, usage);
    }

    public DocumentHubController(CurrentAccount currentAccount, RequestLimiter limiter, CategoryService categories,
                                 DocumentService documents, SearchService search, UsageService usage) {
        this.currentAccount = Objects.requireNonNull(currentAccount, "currentAccount");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.categories = Objects.requireNonNull(categories, "categories");
        this.documents = Objects.requireNonNull(documents, "documents");
        this.search = Objects.requireNonNull(search, "search");
        this.usage = Objects.requireNonNull(usage, "usage");
    }

    @GetMapping(BASE + "/categories")
    ResponseEntity<Object> listCategories(HttpServletRequest request) {
        AccountId account = admit(request, RequestKind.READ);
        RequestInput.query(request, Set.of());
        return json(HttpStatus.OK, CategoryListResponse.from(categories.list(account)));
    }

    @PostMapping(BASE + "/categories")
    ResponseEntity<Object> createCategory(HttpServletRequest request) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        var body = RequestInput.body(request, Set.of("name"), Set.of(), RequestInput.invalid());
        var created = categories.create(account, body.text("name"),
                RequestInput.singleHeader(request, IDEMPOTENCY_KEY));
        return json(HttpStatus.CREATED, CategoryResponse.from(created.value()));
    }

    @PatchMapping(CATEGORY)
    ResponseEntity<Object> renameCategory(HttpServletRequest request, @PathVariable("categoryId") String rawId) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        CategoryId id = categoryId(rawId);
        var body = RequestInput.body(request, Set.of("name", "expectedVersion"), Set.of(), RequestInput.invalid());
        return json(HttpStatus.OK, CategoryResponse.from(
                categories.rename(account, id, body.text("name"), body.integer("expectedVersion"))));
    }

    @DeleteMapping(CATEGORY)
    ResponseEntity<Object> deleteCategory(HttpServletRequest request, @PathVariable("categoryId") String rawId) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        CategoryId id = categoryId(rawId);
        var query = RequestInput.query(request, Set.of("expectedVersion"));
        categories.delete(account, id, query.requiredInteger("expectedVersion"));
        return noContent();
    }

    @GetMapping(BASE + "/documents")
    ResponseEntity<Object> listDocuments(HttpServletRequest request) {
        AccountId account = admit(request, RequestKind.READ);
        var query = RequestInput.query(request, Set.of("categoryId", "q", "limit", "cursor"));
        return json(HttpStatus.OK, DocumentListResponse.from(search.search(account, new SearchService.Query(
                query.categoryId("categoryId"), query.text("q"), query.integer("limit"), query.text("cursor")))));
    }

    @PostMapping(BASE + "/documents")
    ResponseEntity<Object> createDocument(HttpServletRequest request) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        // categoryId는 생략할 수 있다. 생략하면 기본 문서함에 저장한다(계약 §3.1). null이나 빈 문자열은 여전히 거부한다.
        var body = RequestInput.body(request, Set.of("title", "content"), Set.of("categoryId"), tooLarge());
        var created = documents.create(account, new DocumentService.NewDocument(body.text("title"),
                        body.categoryId("categoryId"), body.text("content"), DocumentSource.WEB),
                RequestInput.singleHeader(request, IDEMPOTENCY_KEY));
        return json(HttpStatus.CREATED, DocumentSummaryResponse.from(created.value()));
    }

    @GetMapping(DOCUMENT)
    ResponseEntity<Object> getDocument(HttpServletRequest request, @PathVariable("documentId") String rawId) {
        AccountId account = admit(request, RequestKind.READ);
        DocumentId id = documentId(rawId);
        RequestInput.query(request, Set.of());
        return json(HttpStatus.OK, DocumentResponse.from(documents.get(account, id)));
    }

    /** 카테고리를 보내면 이동이다. */
    @PatchMapping(DOCUMENT)
    ResponseEntity<Object> updateDocument(HttpServletRequest request, @PathVariable("documentId") String rawId) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        DocumentId id = documentId(rawId);
        var body = RequestInput.body(request, Set.of("expectedVersion"), Set.of("title", "categoryId", "content"),
                tooLarge());
        if (!body.has("title") && !body.has("categoryId") && !body.has("content")) {
            throw RequestInput.invalid();
        }
        return json(HttpStatus.OK, DocumentSummaryResponse.from(documents.update(account, id,
                new DocumentService.DocumentEdit(body.text("title"), body.categoryId("categoryId"),
                        body.text("content")),
                body.integer("expectedVersion"))));
    }

    @DeleteMapping(DOCUMENT)
    ResponseEntity<Object> deleteDocument(HttpServletRequest request, @PathVariable("documentId") String rawId) {
        AccountId account = admit(request, RequestKind.WEB_WRITE);
        DocumentId id = documentId(rawId);
        var query = RequestInput.query(request, Set.of("expectedVersion"));
        documents.delete(account, id, query.requiredInteger("expectedVersion"));
        return noContent();
    }

    @GetMapping(DOCUMENT + "/download")
    ResponseEntity<Object> downloadDocument(HttpServletRequest request, @PathVariable("documentId") String rawId) {
        AccountId account = admit(request, RequestKind.READ);
        DocumentId id = documentId(rawId);
        RequestInput.query(request, Set.of());
        var found = documents.get(account, id);
        return headers(HttpStatus.OK).contentType(MARKDOWN)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        DownloadFileName.contentDisposition(found.document().title().value()))
                .body(found.content().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping(BASE + "/usage")
    ResponseEntity<Object> getUsage(HttpServletRequest request) {
        AccountId account = admit(request, RequestKind.READ);
        RequestInput.query(request, Set.of());
        return json(HttpStatus.OK, UsageResponse.from(usage.get(account)));
    }

    @ExceptionHandler(AccountRejectedException.class)
    ResponseEntity<Object> rejected(AccountRejectedException exception) {
        return error(switch (exception.reason()) {
            case UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED;
            case DEV_AI_NOT_GRANTED -> HttpStatus.FORBIDDEN;
        }, exception.reason().name());
    }

    @ExceptionHandler(RequestLimitExceededException.class)
    ResponseEntity<Object> limited(RequestLimitExceededException exception) {
        return headers(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(exception.retryAfterSeconds()))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("error", "RATE_LIMITED"));
    }

    @ExceptionHandler(DocumentHubException.class)
    ResponseEntity<Object> failed(DocumentHubException exception) {
        HttpStatus status = statusOf(exception.code());
        String code = exception.code().name();
        return exception.field()
                .map(field -> json(status, Map.of("error", code, "field", contractFieldName(field))))
                .orElseGet(() -> error(status, code));
    }

    /**
     * 예상하지 못한 오류. 쓰기가 반영됐는지 알 수 없으므로 같은 키나 같은 버전으로 다시 보내라는 뜻의 503을 준다.
     * 예외 메시지에는 제목이나 본문이 섞일 수 있어 종류와 위치만 적는다.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception exception) {
        StackTraceElement[] stack = exception.getStackTrace();
        log.error("Document hub request failed unexpectedly: type={}, at={}", exception.getClass().getName(),
                stack.length == 0 ? "unknown" : stack[0]);
        return error(HttpStatus.SERVICE_UNAVAILABLE, DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE.name());
    }

    /** 계정이 정해진 뒤, 입력을 읽기 전에 센다. 형식이 틀린 요청도 한 번이다. */
    private AccountId admit(HttpServletRequest request, RequestKind kind) {
        AccountId account = authenticate(request);
        limiter.acquire(account, kind);
        return account;
    }

    private AccountId authenticate(HttpServletRequest request) {
        AccountId account = currentAccount.verify(RequestInput.singleHeader(request, HttpHeaders.AUTHORIZATION));
        if (account == null) {
            throw new AccountRejectedException(AccountRejectedException.Reason.UNAUTHENTICATED);
        }
        return account;
    }

    /** 형식이 틀린 번호도 없는 자원이다. */
    private static CategoryId categoryId(String raw) {
        return new CategoryId(JsonInput.uuid(raw)
                .orElseThrow(() -> new DocumentHubException(DocumentHubErrorCode.CATEGORY_NOT_FOUND)));
    }

    private static DocumentId documentId(String raw) {
        return new DocumentId(JsonInput.uuid(raw)
                .orElseThrow(() -> new DocumentHubException(DocumentHubErrorCode.DOCUMENT_NOT_FOUND)));
    }

    private static DocumentHubException tooLarge() {
        return new DocumentHubException(DocumentHubErrorCode.DOCUMENT_TOO_LARGE);
    }

    private static HttpStatus statusOf(DocumentHubErrorCode code) {
        return switch (code) {
            case INVALID_REQUEST, INVALID_CURSOR -> HttpStatus.BAD_REQUEST;
            case DOCUMENT_HUB_CLOSED -> HttpStatus.FORBIDDEN;
            case CATEGORY_NOT_FOUND, DOCUMENT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case VERSION_CONFLICT, CATEGORY_NAME_CONFLICT, CATEGORY_NOT_EMPTY, CATEGORY_LIMIT_REACHED,
                 DOCUMENT_LIMIT_REACHED, STORAGE_QUOTA_EXCEEDED, IDEMPOTENCY_KEY_REUSED -> HttpStatus.CONFLICT;
            case DOCUMENT_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case TEMPORARILY_UNAVAILABLE, WRITES_PAUSED -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    /** 서비스가 쓰는 항목 이름을 API의 이름으로 바꾼다. */
    private static String contractFieldName(String field) {
        return switch (field) {
            case "query" -> "q";
            case "idempotencyKey" -> IDEMPOTENCY_KEY;
            default -> field;
        };
    }

    private static ResponseEntity<Object> error(HttpStatus status, String code) {
        return json(status, Map.of("error", code));
    }

    private static ResponseEntity<Object> json(HttpStatus status, Object body) {
        return headers(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static ResponseEntity<Object> noContent() {
        return headers(HttpStatus.NO_CONTENT).build();
    }

    private static ResponseEntity.BodyBuilder headers(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff");
    }
}
