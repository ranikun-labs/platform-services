package com.ranikunlabs.platform.identity.adapter.enrollment;

import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentConflictException;
import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentDetails;
import com.ranikunlabs.platform.identity.application.registration.CarelogRegistrationCoordinator.EnrollmentUnavailableException;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class CarelogEnrollmentHttpAdapterTest {
    private static final UUID ACCOUNT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final String ORIGIN = "http://carelog.example.test";
    private static final String TOKEN = "enrollment-token-01234567890123456789";
    private static final EnrollmentDetails DETAILS = new EnrollmentDetails("user", "test@example.test", "Name");
    private MockRestServiceServer server;
    private CarelogEnrollmentHttpAdapter adapter;
    private Logger adapterLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(ORIGIN);
        server = MockRestServiceServer.bindTo(builder).build();
        adapter = new CarelogEnrollmentHttpAdapter(builder.build(), TOKEN);
        adapterLogger = (Logger) LoggerFactory.getLogger(CarelogEnrollmentHttpAdapter.class);
        logs = new ListAppender<>();
        logs.start();
        adapterLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        adapterLogger.detachAppender(logs);
    }

    /** Asserts exactly one failure WARN with the expected fields, and that no secret or identifier leaked. */
    private void assertSingleFailureLog(String expectedFields) {
        List<ILoggingEvent> events = logs.list;
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getLevel()).isEqualTo(Level.WARN);
        assertThat(events.get(0).getFormattedMessage()).isEqualTo("carelog_enrollment_failed " + expectedFields);
        String all = events.get(0).getFormattedMessage();
        assertThat(all).doesNotContain(TOKEN, "Bearer", ACCOUNT.toString(), "test@example.test",
                "carelog.example.test", "/api/v1", "user", "Name");
    }

    private void expectRequest() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(header("Authorization", "Bearer enrollment-token-01234567890123456789"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"userId\":\"user\",\"email\":\"test@example.test\",\"name\":\"Name\"}", true))
                .andRespond(withStatus(HttpStatus.CREATED));
    }

    @Test
    void sendsExactFlatProductFieldsAndAcceptsEmptyCreated() throws Exception {
        expectRequest();
        adapter.ensureEnrolled(ACCOUNT, DETAILS);
        server.verify();
        assertThat(DETAILS.toString()).doesNotContain("user", "example", "Name");
    }

    @Test
    void authenticatedConflictIsTerminal() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withStatus(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentConflictException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 204, 301, 400, 401, 403, 404, 429, 500, 503})
    void otherStatusesRemainRetryable(int code) {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withRawStatus(code));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
    }

    @Test
    void nonEmpty201AndTransportErrorsRemainRetryable() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withStatus(HttpStatus.CREATED).body("unexpected"));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        server.reset();
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("timeout"); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
    }

    @Test
    void statusFailureLogsStatusCodeOnly() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=status status=503 exception=-");
    }

    @Test
    void nonEmpty201LogsOtherWithStatus() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withStatus(HttpStatus.CREATED).body("unexpected"));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=other status=201 exception=-");
    }

    @Test
    void conflictIsNotLoggedAsFailure() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(withStatus(HttpStatus.CONFLICT));
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentConflictException.class);
        assertThat(logs.list).isEmpty();
    }

    @Test
    void timeoutLogsTimeoutReasonWithCauseClassOnly() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT, read timed out",
                        new SocketTimeoutException("Read timed out")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=timeout status=- exception=SocketTimeoutException");
    }

    /** JDK HttpClient read timeout: Spring wraps the IOException once in ResourceAccessException. */
    @Test
    void jdkReadTimeoutLogsTimeoutNotIo() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT",
                        new HttpTimeoutException("request timed out")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=timeout status=- exception=HttpTimeoutException");
    }

    /** Same JDK read timeout, but buried one level deeper in the cause chain. */
    @Test
    void jdkReadTimeoutWrappedTwiceLogsTimeout() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT",
                        new IOException("transport", new HttpTimeoutException("request timed out"))); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=timeout status=- exception=HttpTimeoutException");
    }

    /** JDK connect timeout must be checked before the broader HttpTimeoutException (its superclass). */
    @Test
    void jdkConnectTimeoutLogsConnectTimeoutNotIo() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT",
                        new HttpConnectTimeoutException("HTTP connect timed out")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=connect_timeout status=- exception=HttpConnectTimeoutException");
    }

    @Test
    void jdkConnectTimeoutWrappedTwiceLogsConnectTimeout() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT",
                        new IOException("transport", new HttpConnectTimeoutException("HTTP connect timed out"))); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=connect_timeout status=- exception=HttpConnectTimeoutException");
    }

    /** A typed cause deeper in the chain wins over an outer generic IOException. */
    @Test
    void typedCauseBeatsOuterGenericIoException() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT",
                        new IOException("outer", new ConnectException("Connection refused"))); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=connect status=- exception=ConnectException");
    }

    /** A self-referencing cause must terminate via the depth bound and fall back to io. */
    @Test
    void selfCyclicCauseChainTerminates() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("I/O error on PUT", new SelfCausingIoException()); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=io status=- exception=SelfCausingIoException");
    }

    private static final class SelfCausingIoException extends IOException {
        @Override
        public synchronized Throwable getCause() { return this; }
    }

    /**
     * Real JDK transport through the production factory setup (JdkClientHttpRequestFactory with a read
     * timeout) against a local socket that accepts the connection but never responds.
     */
    @Test
    void realJdkReadTimeoutThroughProductionTransportLogsTimeout() throws Exception {
        // 클라이언트 URL이 127.0.0.1 고정이므로 소켓도 같은 IPv4 주소에 명시적으로 바인드한다 (IPv6 우선 환경 대비).
        try (ServerSocket stalled = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER).build();
            var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(httpClient);
            factory.setReadTimeout(Duration.ofMillis(300));
            RestClient realClient = RestClient.builder()
                    .baseUrl("http://127.0.0.1:" + stalled.getLocalPort())
                    .requestFactory(factory).build();
            var realAdapter = new CarelogEnrollmentHttpAdapter(realClient, TOKEN);
            assertThatThrownBy(() -> realAdapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
            assertSingleFailureLog("reason=timeout status=- exception=HttpTimeoutException");
        }
    }

    @Test
    void connectFailureLogsConnectReasonWithoutHostname() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("connect failed",
                        new UnknownHostException("carelog.example.test")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=connect status=- exception=UnknownHostException");
    }

    @Test
    void refusedConnectionLogsConnectReason() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("connect failed",
                        new ConnectException("Connection refused")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=connect status=- exception=ConnectException");
    }

    @Test
    void tlsFailureLogsTlsReason() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("handshake",
                        new SSLHandshakeException("PKIX path building failed")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=tls status=- exception=SSLHandshakeException");
    }

    @Test
    void otherIoFailureLogsIoReason() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new ResourceAccessException("io",
                        new IOException("Connection reset")); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=io status=- exception=IOException");
    }

    @Test
    void unexpectedRuntimeFailureLogsOtherReason() {
        server.expect(requestTo(ORIGIN + "/api/v1/internal/v1/identity/carelog/enrollments/" + ACCOUNT))
                .andRespond(request -> { throw new IllegalStateException("secret " + TOKEN); });
        assertThatThrownBy(() -> adapter.ensureEnrolled(ACCOUNT, DETAILS)).isInstanceOf(EnrollmentUnavailableException.class);
        assertSingleFailureLog("reason=other status=- exception=IllegalStateException");
    }

    @Test
    void configurationIsDisabledByDefaultAndEnabledOnlyWithValidProperties() {
        var runner = new ApplicationContextRunner().withUserConfiguration(CarelogEnrollmentClientConfiguration.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(CarelogEnrollmentHttpAdapter.class));
        runner.withPropertyValues("platform.identity.carelog-enrollment.enabled=true").run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("platform.identity.carelog-enrollment.enabled=true",
                "platform.identity.carelog-enrollment.base-url=https://carelog.example.test",
                "platform.identity.carelog-enrollment.credential=enrollment-token-01234567890123456789")
                .run(context -> assertThat(context).hasSingleBean(CarelogEnrollmentHttpAdapter.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://carelog.example.test", "http://localhost", "http://127.0.0.2"})
    void rejectsNonLoopbackCleartextOrigins(String origin) {
        var properties = new CarelogEnrollmentProperties();
        properties.setBaseUrl(origin);
        assertThatThrownBy(properties::requiredBaseUri).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void permitsLiteralLoopbackForLocalTestsAndHttpsForServices() {
        var properties = new CarelogEnrollmentProperties();
        for (String origin : new String[]{"http://127.0.0.1:8080", "http://[::1]:8080", "https://carelog.example.test"}) {
            properties.setBaseUrl(origin);
            assertThat(properties.requiredBaseUri().toString()).isEqualTo(origin);
        }
    }
}
