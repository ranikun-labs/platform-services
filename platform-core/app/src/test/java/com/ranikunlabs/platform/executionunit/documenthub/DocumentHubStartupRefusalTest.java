package com.ranikunlabs.platform.executionunit.documenthub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * 프로필이 틀리거나 필수 설정이 빠지면 기동이 멈춘다. 실제 AWS 호출은 일어나지 않는다.
 *
 * <p>설정 값은 명령행 인자로 준다. 프로필 파일의 자리값보다 우선한다. {@code SpringApplicationBuilder.properties}는
 * 기본값이라 프로필 파일이 덮어쓰므로 쓰지 않는다.
 */
class DocumentHubStartupRefusalTest {

    private static final String SERVER_PORT = "--server.port=0";
    private static final String RELATIONAL_EXCLUDE = "--spring.autoconfigure.exclude="
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration,"
            + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
            + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";
    private static final String TABLE = "--platform.document-hub.table=test-document-hub";
    private static final String ALIAS =
            "--platform.document-hub.identity-alias-arn=arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub";

    @BeforeAll
    static void region() {
        DocumentHubTestEnvironment.apply();
    }

    /**
     * 프로필 없이 뜨면 설정 빈의 생성자 검사가 멈춘다. 다른 자동 구성(관계형 저장소 등)의 오류가 먼저 나지 않도록
     * 관계형 자동 구성을 명령행에서 제외한다. 생성자 검사를 지우면 이 시험은 실패해야 한다(임시 변이로 확인).
     */
    @Test
    void refusesToStartWithoutItsOwnProfileWithTheProfileMessage() {
        assertThatThrownBy(() -> plain().run(args(SERVER_PORT, TABLE, ALIAS, RELATIONAL_EXCLUDE)))
                .satisfies(e -> assertThat(rootMessage(e)).contains("The document hub unit starts only with profile "
                        + DocumentHubExecutionUnitConfiguration.PROFILE));
    }

    @Test
    void refusesToStartTogetherWithLambdaOrAnotherUnitProfile() {
        assertThatThrownBy(() -> plain().profiles(DocumentHubExecutionUnitConfiguration.PROFILE, "lambda")
                .run(args(SERVER_PORT, TABLE, ALIAS)))
                .satisfies(e -> assertThat(rootMessage(e)).contains("Mutually exclusive"));
        assertThatThrownBy(() -> plain().profiles(DocumentHubExecutionUnitConfiguration.PROFILE, "lambda-shared-ai")
                .run(args(SERVER_PORT, TABLE, ALIAS)))
                .satisfies(e -> assertThat(rootMessage(e)).contains("Mutually exclusive"));
    }

    @Test
    void aMissingTableFailsStartupAndNamesTheVariable() {
        assertThatThrownBy(() -> builder().run(args(SERVER_PORT, ALIAS)))
                .satisfies(e -> assertThat(rootMessage(e)).contains("PLATFORM_DOCUMENT_HUB_TABLE"));
    }

    @Test
    void aMissingIdentityAliasFailsStartupAndNamesTheVariable() {
        assertThatThrownBy(() -> builder().run(args(SERVER_PORT, TABLE)))
                .satisfies(e -> assertThat(rootMessage(e)).contains("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN"));
    }

    @Test
    void anIdentityArnWithAnotherAliasFailsStartup() {
        assertThatThrownBy(() -> builder().run(args(SERVER_PORT, TABLE,
                "--platform.document-hub.identity-alias-arn=arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:live")))
                .satisfies(e -> assertThat(rootMessage(e)).contains("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN"));
    }

    /** 프로필을 붙이지 않은 실행. */
    private static SpringApplicationBuilder plain() {
        return new SpringApplicationBuilder(DocumentHubExecutionUnitConfiguration.class)
                .web(WebApplicationType.NONE);
    }

    /** 이 단위의 프로필만 켠 실행. */
    private static SpringApplicationBuilder builder() {
        return plain().profiles(DocumentHubExecutionUnitConfiguration.PROFILE);
    }

    /** 승인값의 한도 설정. 값이 없으면 기동이 멈추므로 모든 시험에 함께 넣는다. */
    private static final String[] LIMITS = {
            "--platform.document-hub.limits.max-storage-bytes=10485760",
            "--platform.document-hub.limits.max-categories=30",
            "--platform.document-hub.limits.max-documents=200",
            "--platform.document-hub.limits.max-content-bytes=102400",
            "--platform.document-hub.request-limits.reads-per-minute=60",
            "--platform.document-hub.request-limits.web-writes-per-minute=20",
            "--platform.document-hub.request-limits.web-writes-per-day=500",
            "--platform.document-hub.request-limits.ai-creates-per-minute=10",
            "--platform.document-hub.request-limits.ai-creates-per-day=100",
            "--platform.document-hub.writes=enabled"};

    private static String[] args(String... base) {
        var all = new java.util.ArrayList<>(java.util.List.of(base));
        all.addAll(java.util.List.of(LIMITS));
        return all.toArray(String[]::new);
    }

    private static String rootMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return String.valueOf(current.getMessage());
    }
}
