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
