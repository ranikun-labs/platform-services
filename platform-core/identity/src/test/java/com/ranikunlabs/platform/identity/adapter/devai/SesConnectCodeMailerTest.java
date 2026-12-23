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

/** 연결 확인 메일(부록 M.7.5)의 내용과 실패 처리. */
class SesConnectCodeMailerTest {

    private static final java.time.Duration TIMEOUT = java.time.Duration.ofSeconds(5);

    @Test
    void theMailHasTheAppNameCodeAndValidityWithoutLinksAndTheCodeIsNotInTheSubject() throws Exception {
        SesV2Client client = mock(SesV2Client.class);
        new SesConnectCodeMailer(() -> client, "noreply@dev.example.test", TIMEOUT).send("user@example.com", "Test App", "123456", 300);

        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client).sendEmail(captor.capture());
        SendEmailRequest request = captor.getValue();
        assertThat(request.destination().toAddresses()).containsExactly("user@example.com");
        assertThat(request.content().simple().body().text().data()).contains("Test App", "123456", "5분", "직접 요청하지 않았다면")
                .doesNotContain("http", "user@example.com");
        assertThat(request.content().simple().subject().data()).doesNotContain("123456");
        assertThat(request.overrideConfiguration().orElseThrow().apiCallTimeout()).contains(TIMEOUT);
    }

    @Test
    void aFailureCarriesNeitherTheCodeNorTheAddressAndABlankSenderIsRefused() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenThrow(AwsServiceException.builder().message("rejected user@example.com 123456").build());
        assertThatThrownBy(() -> new SesConnectCodeMailer(() -> client, "noreply@dev.example.test", TIMEOUT)
                .send("user@example.com", "Test App", "123456", 300))
                .isInstanceOf(SendFailedException.class).hasNoCause()
                .hasMessageNotContaining("123456").hasMessageNotContaining("user@example.com");
        assertThatThrownBy(() -> new SesConnectCodeMailer(() -> client, " ", TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
    }
}
