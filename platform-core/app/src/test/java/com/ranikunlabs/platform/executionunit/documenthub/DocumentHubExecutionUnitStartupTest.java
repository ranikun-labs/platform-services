package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.documenthub.adapter.ai.DocumentHubAiEntry;
import com.ranikunlabs.platform.documenthub.adapter.http.DocumentHubController;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.PausedWritesStore;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;

/**
 * 문서 허브 실행 단위를 실제로 띄운다. AWS 클라이언트는 가짜이고 Identity도 가짜 응답이다. Docker와 Redis는 필요 없다.
 */
@SpringBootTest(
        classes = DocumentHubExecutionUnitConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "platform.document-hub.table=test-document-hub",
                "platform.document-hub.identity-alias-arn="
                        + "arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub",
                "platform.document-hub.cors.allowed-origins=https://fe.example.test",
                "platform.document-hub.limits.max-storage-bytes=10485760",
                "platform.document-hub.limits.max-categories=30",
                "platform.document-hub.limits.max-documents=200",
                "platform.document-hub.limits.max-content-bytes=102400",
                "platform.document-hub.request-limits.reads-per-minute=60",
                "platform.document-hub.request-limits.web-writes-per-minute=20",
                "platform.document-hub.request-limits.web-writes-per-day=500",
                "platform.document-hub.request-limits.ai-creates-per-minute=10",
                "platform.document-hub.request-limits.ai-creates-per-day=100",
                "platform.document-hub.writes=enabled"
        })
@AutoConfigureMockMvc
@ActiveProfiles("lambda-document-hub")
class DocumentHubExecutionUnitStartupTest {

    private static final String BASE = DocumentHubController.BASE;
    private static final String ORIGIN = "https://fe.example.test";
    private static final String SENTINEL = "SENTINEL-DOC-TITLE-7f3a";

    static {
        DocumentHubTestEnvironment.apply();
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private LambdaClient identityClient;

    @Autowired
    private DynamoDbClient dynamo;

    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
    }

    @Test
    void startsWithTheDocumentHubBeansAndNothingFromIdentityOrSharedAi() {
        assertThat(context.getBeansOfType(DocumentHubController.class)).hasSize(1);
        assertThat(context.getBeansOfType(DocumentHubAiEntry.class)).hasSize(1);
        for (String name : context.getBeanDefinitionNames()) {
            String className = context.getBean(name).getClass().getName();
            assertThat(className).as("bean %s", name)
                    .doesNotStartWith("com.ranikunlabs.platform.identity.")
                    .doesNotStartWith("com.ranikunlabs.platform.sharedai.")
                    .doesNotStartWith("com.ranikunlabs.platform.core.");
        }
        assertThat(context.getBeanNamesForType(DataSource.class)).isEmpty();
        assertThat(context.getBeanNamesForType(RedisConnectionFactory.class)).isEmpty();
        // writes=enabled이면 쓰기 중단 감싸개가 연결되지 않는다.
        assertThat(context.getBean(DocumentHubStore.class)).isNotInstanceOf(PausedWritesStore.class);
    }

    @Test
    void healthAnswers200WithoutRedis() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void anUnauthenticatedWebRequestIsRefusedBeforeAnyBodyIsRead() throws Exception {
        mvc.perform(get(BASE + "/usage"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("UNAUTHENTICATED")));
    }

    @Test
    void corsAllowsOnlyTheConfiguredExactOriginAndTheContractMethods() throws Exception {
        mvc.perform(options(BASE + "/usage").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "authorization,content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));

        mvc.perform(options(BASE + "/usage").header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        mvc.perform(options(BASE + "/usage").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "PUT"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        mvc.perform(options(BASE + "/usage").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "x-internal-token"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void aFailingWriteNeverLogsTheTitleBodyOrAccount() throws Exception {
        UUID account = UUID.randomUUID();
        when(identityClient.invoke(any(InvokeRequest.class))).thenReturn(InvokeResponse.builder()
                .statusCode(200)
                .payload(SdkBytes.fromUtf8String("{\"accountId\":\"" + account + "\"}"))
                .build());
        when(dynamo.transactWriteItems(any(software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest.class)))
                .thenThrow(new IllegalStateException("boom " + SENTINEL));
        when(dynamo.query(any(software.amazon.awssdk.services.dynamodb.model.QueryRequest.class)))
                .thenThrow(new IllegalStateException("boom " + SENTINEL));
        when(dynamo.getItem(any(software.amazon.awssdk.services.dynamodb.model.GetItemRequest.class)))
                .thenThrow(new IllegalStateException("boom " + SENTINEL));

        String body = "{\"title\":\"" + SENTINEL + "\",\"categoryId\":\"" + UUID.randomUUID()
                + "\",\"content\":\"" + SENTINEL + "\"}";
        mvc.perform(post(BASE + "/documents").header("Authorization", "Bearer test-token")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content(body))
                .andExpect(status().isServiceUnavailable());

        assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)).noneMatch(m -> m.contains(SENTINEL));
        assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)).noneMatch(m -> m.contains(account.toString()));
        assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage)).noneMatch(m -> m.contains("test-token"));
    }

}
