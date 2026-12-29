package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 실제 조립에서 나가는 가입 안내 메일의 문구(RPL-673). 예전 스위치 값이 남아 있어도 같다. */
class DevAiSignupNoticeWiringTest {

    @Test
    void theNoticePointsToTheSignupScreenWhateverIsLeftInTheRetiredSwitch() {
        String text = notice();
        assertThat(text).contains("인증은 가입하던 화면에서 마쳐 주세요. 그 화면이 없으면 잠시 뒤 다시 가입해 주세요.")
                .doesNotContain("아이디", "인증번호");
        for (String value : new String[] {"true", "false", ""}) {
            assertThat(notice("PLATFORM_IDENTITY_DEVAIAUTH_EMAILSIGNUP_ENABLED=" + value)).as(value).isEqualTo(text);
        }
    }

    private static String notice(String... properties) {
        SesV2Client ses = mock(SesV2Client.class);
        new DevAiAuthFlowTest.Env().runner(properties).withBean(SesV2Client.class, () -> ses)
                .withPropertyValues("platform.identity.dev-ai-auth.sender=ses",
                        "platform.identity.dev-ai-auth.ses-from-address=noreply@dev.example.test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var signup = context.getBean(DevAiAuthConfiguration.DevAiAuthServices.class).signup();
                    signup.signup("mina.dev", "mina@example.com", "correct-horse", DevMailboxes.AGREED);
                    signup.signup("mina.two", "mina@example.com", "correct-horse", DevMailboxes.AGREED);
                });
        ArgumentCaptor<SendEmailRequest> sent = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendEmail(sent.capture());
        return sent.getValue().content().simple().body().text().data();
    }
}
