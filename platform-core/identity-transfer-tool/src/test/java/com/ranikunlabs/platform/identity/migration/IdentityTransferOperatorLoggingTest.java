package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * 운영자 도구의 로그 수준(NOTE 4). SDK 요청 로그와 HTTP 와이어 로그가 DEBUG로 나오면 요청 내용이 콘솔로 샌다.
 * 도구 모듈의 logback.xml이 루트를 WARN으로 둔다는 사실을 확인한다. 이 설정을 지우면 이 시험이 실패한다.
 */
class IdentityTransferOperatorLoggingTest {

    @Test
    void sdkRequestAndWireLoggingStayBelowDebug() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        assertThat(context.getLogger("software.amazon.awssdk.request").isDebugEnabled()).isFalse();
        assertThat(context.getLogger("org.apache.http.wire").isDebugEnabled()).isFalse();
        assertThat(context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel()).isEqualTo(Level.WARN);
    }
}
