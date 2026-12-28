package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SES 클라이언트를 모의로 쓴다. 실제 SES 호출은 하지 않는다. */
class SesVerificationCodeSenderTest {

    @Test
    void sendsOneMessageFromTheConfiguredAddressWithTheCodeOnlyInTheBody() throws Exception {
        SesV2Client client = mock(SesV2Client.class);
        new SesVerificationCodeSender(() -> client, "noreply@dev.example.test").send("user@example.com", "123456", 600);

        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client).sendEmail(captor.capture());
        SendEmailRequest request = captor.getValue();
        assertThat(request.fromEmailAddress()).isEqualTo("noreply@dev.example.test");
        assertThat(request.destination().toAddresses()).containsExactly("user@example.com");
        assertThat(request.content().simple().body().text().data()).contains("123456");
        assertThat(request.content().simple().subject().data()).doesNotContain("123456");
    }

    @Test
    void sdkFailureBecomesSendFailedWithoutCodeOrAddressInTheMessage() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenThrow(AwsServiceException.builder().message("rejected user@example.com 123456").build());
        assertThatThrownBy(() -> new SesVerificationCodeSender(() -> client, "noreply@dev.example.test")
                .send("user@example.com", "123456", 600))
                .isInstanceOf(SendFailedException.class)
                .hasMessageNotContaining("123456")
                .hasMessageNotContaining("user@example.com");
    }

    private static String noticeBody(String webOrigin) {
        return noticeBody(webOrigin, false);
    }

    private static String noticeBody(String webOrigin, boolean emailSignup) {
        SesV2Client client = mock(SesV2Client.class);
        new SesVerificationCodeSender(() -> client, "noreply@dev.example.test", VerificationMailFormat.TEXT, webOrigin, emailSignup)
                .notifyRegistrationNotCreated("user@example.com");
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client).sendEmail(captor.capture());
        SendEmailRequest request = captor.getValue();
        assertThat(request.fromEmailAddress()).isEqualTo("noreply@dev.example.test");
        assertThat(request.destination().toAddresses()).containsExactly("user@example.com");
        assertThat(request.content().simple().subject().data()).isEqualTo("[Dev AI] 새 계정이 만들어지지 않았습니다");
        return request.content().simple().body().text().data();
    }

    @Test
    void theSignupNoticeSaysNoAccountWasCreatedAndLinksOnlyToAConfiguredHttpsOrigin() {
        String plain = noticeBody("");
        assertThat(plain).isEqualTo("""
                이 이메일 주소로 Dev AI 가입 요청이 있었지만, 새 계정은 만들어지지 않았습니다.

                이미 가입하셨다면 로그인해 주세요. 처음이시라면 다른 아이디로 다시 가입해 주세요.
                가입 후 이메일 인증을 마치지 않았다면, 로그인을 시도하면 나오는 '이메일 인증을 아직 마치지 않았나요?'에서 인증번호를 다시 받거나 잠시 뒤 다시 시도해 주세요.

                본인이 요청하지 않았다면 이 메일을 무시하셔도 됩니다.
                """).doesNotContain("user@example.com");
        assertThat(noticeBody("https://web.example.test")).contains("\nhttps://web.example.test\n");
        assertThat(noticeBody(null)).isEqualTo(plain);
        assertThat(noticeBody("http://web.example.test")).isEqualTo(plain);
        assertThat(noticeBody("https://*.example.test")).isEqualTo(plain);
    }

    /** 아이디 없는 가입이 켜져 있을 때의 안내(RPL-673). */
    @Test
    void theSignupNoticeForEmailSignupPointsToTheSignupScreen() {
        assertThat(noticeBody("https://web.example.test", true)).isEqualTo("""
                이 이메일 주소로 Dev AI 가입 요청이 있었지만, 새 계정은 만들어지지 않았습니다.

                이미 가입하셨다면 로그인해 주세요.
                인증은 가입하던 화면에서 마쳐 주세요. 그 화면이 없으면 잠시 뒤 다시 가입해 주세요.
                https://web.example.test

                본인이 요청하지 않았다면 이 메일을 무시하셔도 됩니다.
                """).doesNotContain("아이디", "인증번호", "user@example.com");
    }

    @Test
    void aFailedSignupNoticeIsSwallowed() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenThrow(AwsServiceException.builder().message("rejected user@example.com").build());
        new SesVerificationCodeSender(() -> client, "noreply@dev.example.test").notifyRegistrationNotCreated("user@example.com");
        verify(client).sendEmail(any(SendEmailRequest.class));
    }

    /** 실제 SDK 클라이언트를 로컬 HTTP 서버에 붙인다. 자격 증명은 가짜 값이고 AWS로 나가지 않는다. */
    private static SesV2Client localClient(okhttp3.mockwebserver.MockWebServer server) {
        return SesVerificationCodeSender.clientBuilder()
                .endpointOverride(server.url("/").uri())
                .region(software.amazon.awssdk.regions.Region.AP_NORTHEAST_2)
                .credentialsProvider(software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                        software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static okhttp3.mockwebserver.MockResponse accepted(long delayMillis) {
        return new okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"MessageId\":\"m\"}").setHeadersDelay(delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Test
    void aVerificationSendSlowerThanTheNoticeLimitStillSucceeds() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer(); var client = localClient(server)) {
            server.enqueue(accepted(1_500));
            new SesVerificationCodeSender(() -> client, "noreply@dev.example.test").send("user@example.com", "123456", 600);
            assertThat(server.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void aVerificationSendThatTimesOutIsAnOrdinarySendFailureWithoutAResend() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer(); var client = localClient(server)) {
            server.enqueue(accepted(6_000));
            server.enqueue(accepted(0));
            long start = System.nanoTime();
            assertThatThrownBy(() -> new SesVerificationCodeSender(() -> client, "noreply@dev.example.test")
                    .send("user@example.com", "123456", 600))
                    .isInstanceOf(SendFailedException.class).hasMessage("mail send failed");
            assertThat(System.nanoTime() - start).isBetween(2_900_000_000L, 5_500_000_000L);
            assertThat(server.getRequestCount()).isEqualTo(1);
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
        }
    }

    @Test
    void aSlowNoticeIsCutOffQuietlyWithoutAResend() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer(); var client = localClient(server)) {
            // 첫 호출의 클래스 로딩 시간을 빼고 재기 위해 한 번 보내 둔다.
            server.enqueue(accepted(0));
            server.enqueue(accepted(5_000));
            server.enqueue(accepted(0));
            var sender = new SesVerificationCodeSender(() -> client, "noreply@dev.example.test");
            sender.send("user@example.com", "123456", 600);
            long start = System.nanoTime();
            sender.notifyRegistrationNotCreated("user@example.com");
            assertThat(System.nanoTime() - start).isBetween(900_000_000L, 4_000_000_000L);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void aTemporaryRefusalIsRetriedOnceOnly() throws Exception {
        try (var server = new okhttp3.mockwebserver.MockWebServer(); var client = localClient(server)) {
            for (int i = 0; i < 3; i++) {
                server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(503));
            }
            assertThatThrownBy(() -> new SesVerificationCodeSender(() -> client, "noreply@dev.example.test")
                    .send("user@example.com", "123456", 600)).isInstanceOf(SendFailedException.class);
            assertThat(server.getRequestCount()).isEqualTo(2);
        }
    }

    @Test
    void blankFromAddressIsRefused() {
        assertThatThrownBy(() -> new SesVerificationCodeSender(() -> mock(SesV2Client.class), " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theClientIsCreatedOnFirstSendAndAFactoryFailureIsASendFailure() throws Exception {
        java.util.concurrent.atomic.AtomicInteger created = new java.util.concurrent.atomic.AtomicInteger();
        SesV2Client client = mock(SesV2Client.class);
        SesVerificationCodeSender sender = new SesVerificationCodeSender(() -> {
            created.incrementAndGet();
            return client;
        }, "noreply@dev.example.test");
        assertThat(created).hasValue(0);
        sender.send("user@example.com", "123456", 600);
        assertThat(created).hasValue(1);

        SesVerificationCodeSender broken = new SesVerificationCodeSender(() -> {
            throw new IllegalStateException("no region");
        }, "noreply@dev.example.test");
        assertThatThrownBy(() -> broken.send("user@example.com", "123456", 600)).isInstanceOf(SendFailedException.class);
    }
}
