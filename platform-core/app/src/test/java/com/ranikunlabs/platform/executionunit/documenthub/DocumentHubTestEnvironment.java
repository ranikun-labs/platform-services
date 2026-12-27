package com.ranikunlabs.platform.executionunit.documenthub;

/**
 * 시험 JVM의 공통 환경. AWS SDK 클라이언트를 만들 때 리전이 필요하므로 자리값을 넣는다. 자격증명은 호출 때만 찾는다.
 * 값은 모두 테스트 자리값이며 비밀값이 아니다.
 */
final class DocumentHubTestEnvironment {

    static final String REGION = "ap-northeast-2";

    private DocumentHubTestEnvironment() {
    }

    static void apply() {
        System.setProperty("aws.region", REGION);
    }
}
