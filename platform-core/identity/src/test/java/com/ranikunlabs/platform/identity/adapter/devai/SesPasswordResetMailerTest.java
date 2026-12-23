package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService;
import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService.Changed;
import com.ranikunlabs.platform.identity.application.devai.DevAiPasswordResetService.RequestResult;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetMailer;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore.Account;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore.Code;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 재설정 메일의 문구와, 메일 서비스가 느리거나 실패할 때의 동작(부록 P-T5, P-T25)을 확인한다. */
class SesPasswordResetMailerTest {

    private static final Duration TIMEOUT = Duration.ofMillis(300);
    private static final String EMAIL = "user@example.com";

    private static List<SendEmailRequest> sent(SesV2Client client) {
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client, atLeastOnce()).sendEmail(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void theMailsSayOnlyWhatActuallyHappens() throws Exception {
        SesV2Client client = mock(SesV2Client.class);
        var mailer = new SesPasswordResetMailer(() -> client, "from@example.com", TIMEOUT);
        mailer.sendCode(EMAIL, "alice", "123456", 600);
        mailer.sendGoogleNotice(EMAIL);
        mailer.sendChanged(EMAIL, Instant.parse("2026-12-23T00:00:00Z"));

        List<SendEmailRequest> mails = sent(client);
        assertThat(mails).allSatisfy(mail -> {
            assertThat(mail.destination().toAddresses()).containsExactly(EMAIL);
            assertThat(mail.content().simple().subject().data()).doesNotContain("123456");
            assertThat(text(mail)).doesNotContain("http", "즉시", EMAIL);
        });
        assertThat(text(mails.get(0))).contains("alice", "123456", "10분", "이전 코드는 쓸 수 없어요");
        assertThat(text(mails.get(1))).contains("Google").doesNotContain("코드");
        assertThat(text(mails.get(2))).contains("2026-12-23 09:00", "최대 30분").doesNotContain("alice");
    }

    private static String text(SendEmailRequest mail) {
        return mail.content().simple().body().text().data();
    }

    @Test
    void aSilentMailServiceIsCutOffAndTheErrorCarriesNoAddress() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            for (int i = 0; i < 5; i++) {
                server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            }
            server.start();
            try (SesV2Client client = SesV2Client.builder().endpointOverride(server.url("/").uri()).region(Region.US_EAST_1)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
                var mailer = new SesPasswordResetMailer(() -> client, "from@example.com", TIMEOUT);
                long start = System.nanoTime();
                assertThatThrownBy(() -> mailer.sendGoogleNotice(EMAIL)).isInstanceOf(SendFailedException.class)
                        .hasMessageContaining("ApiCallTimeoutException").hasMessageNotContaining(EMAIL).hasNoCause();
                // 첫 호출의 준비 시간을 넉넉히 둔다. 끊지 않으면 SDK 기본값(30초)까지 기다린다.
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
            }
        }
    }

    @Test
    void aMailFailureChangesNeitherTheRequestResponseNorACompletedChange() throws Exception {
        PasswordResetMailer mailer = mock(PasswordResetMailer.class);
        org.mockito.Mockito.doThrow(new SendFailedException("down")).when(mailer).sendCode(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong());
        org.mockito.Mockito.doThrow(new SendFailedException("down")).when(mailer).sendChanged(any(), any());
        PasswordResetStore store = mock(PasswordResetStore.class);
        Account account = new Account(UUID.randomUUID(), EMAIL, "alice");
        when(store.activeOwner(EMAIL)).thenReturn(Optional.of(account));
        when(store.reserveEmailSend(any(), any())).thenReturn(true);
        when(store.reserveDailyMail(anyInt(), any())).thenReturn(Optional.of(1));
        when(store.replaceCode(any(), any(), any(), any())).thenReturn(true);
        when(store.reserveEmailAttempt(any(), any())).thenReturn(true);
        when(store.reserveCodeAttempt(any(), anyInt(), any())).thenReturn(Optional.of(new Code("hash", Long.MAX_VALUE, 1, false)));
        when(store.changePassword(any())).thenReturn(Optional.of(11L));
        var service = new DevAiPasswordResetService(store, (id, email, code) -> "hash", raw -> "bcrypt", mailer,
                Clock.systemUTC(), new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()), 10);

        assertThat(service.request(EMAIL)).isEqualTo(RequestResult.ACCEPTED);
        verify(store, org.mockito.Mockito.never()).audit(any(), any(), any());
        assertThat(service.confirm(EMAIL, "123456", "new-password")).isEqualTo(new Changed(11));
    }
}
