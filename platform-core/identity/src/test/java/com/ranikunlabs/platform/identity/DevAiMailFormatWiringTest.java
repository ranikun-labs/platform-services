package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sesv2.SesV2Client;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 메일 모양 설정이 재설정 메일과 연결 확인 메일에 실제로 전달되는지 확인한다. */
class DevAiMailFormatWiringTest {

    private static DevAiAuthProperties properties(String verificationMail) {
        return new DevAiAuthProperties(true, "dev", "t", "i", "a", "s", "e", "k", List.of("https://o"), null, "ses",
                "noreply@dev.example.test", 1L, 1L, 1, 1L, null, null, null, null, null, null, null, null, null, verificationMail);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable(any())).thenReturn(value);
        return provider;
    }

    @ParameterizedTest
    @CsvSource({",false", "text,false", "other,false", "html,true", "html-image,true"})
    void oneSettingChoosesTheFormatOfTheOtherMails(String setting, boolean html) {
        DevAiAuthProperties properties = properties(setting);
        @SuppressWarnings("unchecked")
        ObjectProvider<SesV2Client> ses = mock(ObjectProvider.class);
        Object reset = new DevAiPasswordResetConfiguration().passwordResetMailer(
                properties, new DevAiPasswordResetProperties(true, 1, null), new MockEnvironment(), ses);
        for (String template : List.of("codeTemplate", "googleTemplate", "changedTemplate")) {
            assertThat(ReflectionTestUtils.getField(reset, template) != null).isEqualTo(html);
        }

        Object connect = ReflectionTestUtils.getField(new DevAiAuthConfiguration().devAiConnectCodeService(
                properties, mock(DynamoDbClient.class), provider(null), provider(Clock.systemUTC()),
                provider(mock(LazySecretKeyProvider.SecretFetcher.class)), ses), "mailer");
        assertThat(ReflectionTestUtils.getField(connect, "template") != null).isEqualTo(html);
        verifyNoInteractions(ses);
    }
}
