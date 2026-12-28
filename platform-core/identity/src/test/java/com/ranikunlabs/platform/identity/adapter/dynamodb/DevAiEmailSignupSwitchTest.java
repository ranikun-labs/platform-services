package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiEmailSignupSwitch;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 이메일 가입 스위치(RPL-673): 기본 꺼짐, 이메일 로그인 없이는 기동 거부, 기동 로그 한 줄. */
class DevAiEmailSignupSwitchTest {

    static final String SIGNUP_ON = DevAiEmailSignupSwitch.SIGNUP + "=true";
    static final String LOGIN_ON = DevAiEmailSignupSwitch.LOGIN + "=true";

    @Test
    void isOffByDefaultAndOnOnlyTogetherWithEmailLogin() {
        assertThat(applied()).isEqualTo("off");
        assertThat(applied(LOGIN_ON)).isEqualTo("off");
        assertThat(applied(SIGNUP_ON, LOGIN_ON)).isEqualTo("on");
    }

    @Test
    void startupIsRefusedWhenEmailLoginIsOff() {
        new DevAiAuthFlowTest.Env().runner(SIGNUP_ON).run(context -> assertThat(context).hasFailed()
                .getFailure().rootCause().hasMessageContaining(DevAiEmailSignupSwitch.LOGIN));
    }

    /** 스위치가 실제로 보내는 가입 안내 메일의 문구까지 이어지는지 본다. */
    @Test
    void theSwitchChoosesTheWordingOfTheSignupNotice() {
        assertThat(notice()).isEqualTo(notice(LOGIN_ON)).contains("다른 아이디로 다시 가입해 주세요", "인증번호를 다시 받거나");
        assertThat(notice(SIGNUP_ON, LOGIN_ON)).contains("인증은 가입하던 화면에서 마쳐 주세요. 그 화면이 없으면 잠시 뒤 다시 가입해 주세요.")
                .doesNotContain("아이디", "인증번호");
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

    private static String applied(String... properties) {
        Logger logger = (Logger) LoggerFactory.getLogger(DevAiAuthConfiguration.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            new DevAiAuthFlowTest.Env().runner(properties).run(context -> assertThat(context).hasNotFailed());
        } finally {
            logger.detachAppender(logs);
        }
        var lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).filter(m -> m.startsWith("dev-ai email signup")).toList();
        assertThat(lines).hasSize(1);
        return lines.get(0).substring("dev-ai email signup applied: ".length());
    }
}
