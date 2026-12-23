package com.ranikunlabs.platform.documenthub.adapter.identity;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.documenthub.adapter.http.AccountRejectedException;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 진짜 SDK 클라이언트로 가짜 Lambda 서버를 부른다. 시간 초과와 함수 실패도 실제 응답 형식으로 확인한다. */
class IdentityCurrentAccountTest {

    private static final String TOKEN = "Bearer secret-token-value";
    private static final UUID ACCOUNT = UUID.randomUUID();

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final AtomicInteger clients = new AtomicInteger();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "{}";
    private volatile String functionError;
    private volatile long delayMillis;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            if (functionError != null) {
                exchange.getResponseHeaders().add("X-Amz-Function-Error", functionError);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        logs.start();
        root.addAppender(logs);
    }

    @AfterEach
    void stop() {
        root.detachAppender(logs);
        server.stop(0);
        executor.shutdownNow();
        // 어떤 결과에서도 토큰과 계정 번호는 로그에 없다.
        assertThat(logs.list).noneMatch(event -> event.getFormattedMessage().contains("secret-token-value")
                || event.getFormattedMessage().contains(ACCOUNT.toString()) || event.getThrowableProxy() != null);
    }

    @Test
    void asksTheDedicatedAliasOnEveryRequest() {
        body = "{\"accountId\":\"" + ACCOUNT + "\"}";
        var account = account(Duration.ofSeconds(5));
        assertThat(clients).as("만들 때는 클라이언트도 만들지 않는다").hasValue(0);

        assertThat(account.verify(TOKEN)).isEqualTo(new AccountId(ACCOUNT));
        assertThat(requests).containsExactly("POST /2015-03-31/functions/identity-function/invocations"
                + "?Qualifier=document-hub {\"authorization\":\"" + TOKEN + "\"}");

        // 앞의 결과를 기억하지 않는다.
        body = "{\"error\":\"UNAUTHENTICATED\"}";
        assertRejected(account, AccountRejectedException.Reason.UNAUTHENTICATED);
        assertThat(requests).hasSize(2);
        assertThat(clients).hasValue(1);
    }

    @Test
    void separatesNotLoggedInFromNotGranted() {
        var account = account(Duration.ofSeconds(5));
        body = "{\"error\":\"UNAUTHENTICATED\"}";
        assertRejected(account, AccountRejectedException.Reason.UNAUTHENTICATED);
        body = "{\"error\":\"DEV_AI_NOT_GRANTED\"}";
        assertRejected(account, AccountRejectedException.Reason.DEV_AI_NOT_GRANTED);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void missingTokenIsRejectedWithoutACall(String authorization) {
        assertThatThrownBy(() -> account(Duration.ofSeconds(5)).verify(authorization))
                .isInstanceOf(AccountRejectedException.class);
        assertThatThrownBy(() -> account(Duration.ofSeconds(5)).verify("Bearer " + "a".repeat(4097)))
                .isInstanceOf(AccountRejectedException.class);
        assertThat(requests).isEmpty();
        assertThat(clients).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "[]", "{}", "not json", "\"text\"", "{\"accountId\":null}", "{\"accountId\":1}", "{\"accountId\":\"\"}",
            "{\"accountId\":\"1-1-1-1-1\"}", "{\"accountId\":\"ABCDEFAB-0000-4000-8000-000000000000\"}",
            "{\"accountId\":\"abcdefab-0000-4000-8000-000000000000\",\"error\":\"UNAUTHENTICATED\"}",
            "{\"accountId\":\"abcdefab-0000-4000-8000-000000000000\",\"extra\":1}",
            "{\"accountId\":\"abcdefab-0000-4000-8000-000000000000\"} {}",
            "{\"error\":\"TEMPORARILY_UNAVAILABLE\"}", "{\"error\":\"SOMETHING_ELSE\"}", "{\"error\":null}",
            "{\"statusCode\":200,\"body\":\"{}\"}"
    })
    void anyOtherAnswerIsUnavailable(String answer) {
        body = answer;
        assertUnavailable(account(Duration.ofSeconds(5)));
    }

    @Test
    void failedFunctionIsUnavailableEvenWhenItsBodyLooksValid() {
        functionError = "Unhandled";
        body = "{\"accountId\":\"" + ACCOUNT + "\"}";
        assertUnavailable(account(Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @ValueSource(ints = {202, 400, 403, 404, 429, 500, 503})
    void everyFailedCallIsUnavailable(int code) {
        status = code;
        body = "{\"accountId\":\"" + ACCOUNT + "\"}";
        assertUnavailable(account(Duration.ofSeconds(5)));
        assertThat(requests).hasSizeLessThanOrEqualTo(2);
    }

    @Test
    void slowAnswerIsCutOffIncludingTheRetry() {
        delayMillis = 5_000;
        body = "{\"accountId\":\"" + ACCOUNT + "\"}";
        long start = System.nanoTime();
        assertUnavailable(account(Duration.ofMillis(500)));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void unreachableOrUnconfiguredIsUnavailable() {
        var account = account(Duration.ofSeconds(5));
        server.stop(0);
        assertUnavailable(account);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "identity-function:live", "identity-function:document-hub",
            "arn:aws:lambda:ap-northeast-2:000000000000:function:identity-function"})
    void theAliasCannotBeChangedByConfiguration(String functionName) {
        assertThatThrownBy(() -> new IdentityCurrentAccount(functionName)).isInstanceOf(IllegalArgumentException.class);
    }

    private IdentityCurrentAccount account(Duration timeout) {
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        return new IdentityCurrentAccount("identity-function", () -> {
            clients.incrementAndGet();
            LambdaClient client = IdentityCurrentAccount.clientBuilder(timeout).endpointOverride(endpoint)
                    .region(Region.AP_NORTHEAST_2).credentialsProvider(AnonymousCredentialsProvider.create()).build();
            return client;
        });
    }

    private static void assertRejected(IdentityCurrentAccount account, AccountRejectedException.Reason reason) {
        assertThat(catchThrowable(() -> account.verify(TOKEN)))
                .isInstanceOfSatisfying(AccountRejectedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static void assertUnavailable(IdentityCurrentAccount account) {
        assertThat(catchThrowable(() -> account.verify(TOKEN)))
                .isInstanceOfSatisfying(DocumentHubException.class, e -> {
                    assertThat(e.code()).isEqualTo(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
                    assertThat(e).hasNoCause().hasMessage("TEMPORARILY_UNAVAILABLE");
                });
    }
}
