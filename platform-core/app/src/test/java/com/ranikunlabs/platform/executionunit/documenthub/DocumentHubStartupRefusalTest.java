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
    private static final String TABLE = "--platform.document-hub.table=test-document-hub";
    private static final String ALIAS =
            "--platform.document-hub.identity-alias-arn=arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub";

    @BeforeAll
    static void region() {
        DocumentHubTestEnvironment.apply();
    }

    /**
     * 프로필 없이 뜨면 설정 빈의 생성자가 항상 실행되어 기동이 멈춘다. 다만 프로필 파일이 빠지면 자동 구성(데이터 원본 등)의
     * 오류가 먼저 보일 수 있어, 이 시험은 기동 실패만 확인한다.
     */
    @Test
    void refusesToStartWithoutItsOwnProfile() {
        assertThatThrownBy(() -> plain().run(SERVER_PORT, TABLE, ALIAS));
    }

    @Test
    void refusesToStartTogetherWithLambdaOrAnotherUnitProfile() {
        assertThatThrownBy(() -> plain().profiles(DocumentHubExecutionUnitConfiguration.PROFILE, "lambda")
                .run(SERVER_PORT, TABLE, ALIAS))
                .satisfies(e -> assertThat(rootMessage(e)).contains("Mutually exclusive"));
        assertThatThrownBy(() -> plain().profiles(DocumentHubExecutionUnitConfiguration.PROFILE, "lambda-shared-ai")
                .run(SERVER_PORT, TABLE, ALIAS))
                .satisfies(e -> assertThat(rootMessage(e)).contains("Mutually exclusive"));
    }

    @Test
    void aMissingTableFailsStartupAndNamesTheVariable() {
        assertThatThrownBy(() -> builder().run(SERVER_PORT, ALIAS))
                .satisfies(e -> assertThat(rootMessage(e)).contains("PLATFORM_DOCUMENT_HUB_TABLE"));
    }

    @Test
    void aMissingIdentityAliasFailsStartupAndNamesTheVariable() {
        assertThatThrownBy(() -> builder().run(SERVER_PORT, TABLE))
                .satisfies(e -> assertThat(rootMessage(e)).contains("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN"));
    }

    @Test
    void anIdentityArnWithAnotherAliasFailsStartup() {
        assertThatThrownBy(() -> builder().run(SERVER_PORT, TABLE,
                "--platform.document-hub.identity-alias-arn=arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:live"))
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

    private static String rootMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return String.valueOf(current.getMessage());
    }
}
