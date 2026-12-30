package com.ranikunlabs.platform.executionunit.documenthub;

/**
 * 문서 허브 Lambda 시험의 공용 설정. 모든 시험 클래스가 이 한 곳을 거치므로 실행 순서와 무관하게 같은 문맥이 만들어진다.
 * 핸들러 문맥은 JVM에서 처음 한 번만 만들어지므로, 설정은 핸들러 클래스를 처음 불러오기 전에 채운다.
 */
final class DocumentHubLambdaTestEnvironment {

    /** 허용 출처 하나. 다른 출처 시험은 이 값과 다른 주소를 쓴다. */
    static final String ALLOWED_ORIGIN = "https://hub.example.test";
    static final String FUNCTION = "arn:aws:lambda:ap-northeast-2:123456789012:function:dev-platform-document-hub";

    private static boolean prepared;

    private DocumentHubLambdaTestEnvironment() {
    }

    static synchronized void prepare() throws ClassNotFoundException {
        if (prepared) {
            return;
        }
        // 리전은 SDK 클라이언트를 만들 때 필요하다. 값은 테스트 자리값이다. 자격증명은 호출 때만 찾는다.
        System.setProperty("aws.region", "ap-northeast-2");
        System.setProperty("PLATFORM_DOCUMENT_HUB_TABLE", "test-document-hub");
        System.setProperty("PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN",
                "arn:aws:lambda:ap-northeast-2:123456789012:function:test-identity:document-hub");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_STORAGE_BYTES", "10485760");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_CATEGORIES", "30");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_DOCUMENTS", "200");
        System.setProperty("PLATFORM_DOCUMENT_HUB_MAX_CONTENT_BYTES", "102400");
        System.setProperty("PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE", "60");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_MINUTE", "20");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_DAY", "500");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_MINUTE", "10");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_DAY", "100");
        // 고치기·지우기 네 값은 전부 있어야 두 동작이 켜진다(전부-또는-없음 규칙). 이 시험은 켠 상태를 본다.
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE", "10");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_DAY", "100");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_MINUTE", "5");
        System.setProperty("PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY", "20");
        System.setProperty("PLATFORM_DOCUMENT_HUB_WRITES", "enabled");
        System.setProperty("PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS", ALLOWED_ORIGIN);
        // 핸들러 첫 초기화(Spring 문맥 시작) 때 Boot가 로그 설정을 다시 잡는다. 로그 시험이 수집기를 붙이기 전에 미리 초기화한다.
        Class.forName(DocumentHubLambdaHandler.class.getName());
        prepared = true;
    }
}
