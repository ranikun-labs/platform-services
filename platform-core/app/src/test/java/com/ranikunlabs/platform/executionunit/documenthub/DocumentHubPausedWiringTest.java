package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.PausedWritesStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

/** writes=paused로 기동하면 실제 저장소 빈이 쓰기 중단 감싸개다(계약 §12.1). enabled 쪽은 StartupTest가 본다. */
@SpringBootTest(
        classes = DocumentHubExecutionUnitConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "platform.document-hub.table=test-document-hub",
                "platform.document-hub.identity-alias-arn="
                        + "arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub",
                "platform.document-hub.cors.allowed-origins=https://fe.example.test",
                "platform.document-hub.limits.max-storage-bytes=10485760",
                "platform.document-hub.limits.max-categories=30",
                "platform.document-hub.limits.max-documents=200",
                "platform.document-hub.limits.max-content-bytes=102400",
                "platform.document-hub.request-limits.reads-per-minute=60",
                "platform.document-hub.request-limits.web-writes-per-minute=20",
                "platform.document-hub.request-limits.web-writes-per-day=500",
                "platform.document-hub.request-limits.ai-creates-per-minute=10",
                "platform.document-hub.request-limits.ai-creates-per-day=100",
                "platform.document-hub.writes=paused"
        })
@ActiveProfiles("lambda-document-hub")
class DocumentHubPausedWiringTest {

    static {
        DocumentHubTestEnvironment.apply();
    }

    @Autowired
    private ApplicationContext context;

    @Test
    void pausedWritesWrapTheStoreBean() {
        assertThat(context.getBean(DocumentHubStore.class)).isInstanceOf(PausedWritesStore.class);
    }
}
