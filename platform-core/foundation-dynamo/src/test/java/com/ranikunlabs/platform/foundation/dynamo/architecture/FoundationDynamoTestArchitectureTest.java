package com.ranikunlabs.platform.foundation.dynamo.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 테스트 클래스(src/test)의 의존 경계. 운영 코드 허용 목록에 시험 전용 라이브러리를 더한 넓은 목록이다.
 * 넓은 목록은 테스트 클래스에만 적용한다({@link ImportOption.OnlyIncludeTests}). 운영 코드 경계는
 * {@link FoundationDynamoArchitectureTest}가 따로 본다.
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation", importOptions = ImportOption.OnlyIncludeTests.class)
class FoundationDynamoTestArchitectureTest {

    private static final String[] TEST_ALLOWED = {
            // JDK
            "java..",
            // 이 모듈 자신
            "com.ranikunlabs.platform.foundation.dynamo..",
            // DynamoDB SDK와 공통 예외
            "software.amazon.awssdk.services.dynamodb..",
            "software.amazon.awssdk.core.exception..",
            // 시험 전용 승인 라이브러리
            "org.junit..",
            "org.assertj..",
            "org.mockito..",
            "com.tngtech.archunit..",
            // 실제 DynamoDB Local 시험용 harness: 컨테이너 기동, 더미 자격증명, 리전 설정
            "org.testcontainers..",
            "software.amazon.awssdk.auth..",
            "software.amazon.awssdk.regions.."
    };

    @ArchTest
    static final ArchRule testsDependOnlyOnApprovedTestLibraries = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.dynamo..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(TEST_ALLOWED)
            .because("foundation-dynamo tests may use only the approved set plus the DynamoDB Local harness");
}
