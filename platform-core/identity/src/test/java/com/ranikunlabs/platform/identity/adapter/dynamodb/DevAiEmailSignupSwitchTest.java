package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.DevAiEmailSignupSwitch;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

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
