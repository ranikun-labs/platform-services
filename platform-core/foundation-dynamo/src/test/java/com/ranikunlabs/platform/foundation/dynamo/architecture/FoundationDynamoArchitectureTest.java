package com.ranikunlabs.platform.foundation.dynamo.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 운영 코드(src/main)의 의존 경계. 테스트 클래스는 여기서 가져오지 않는다({@link ImportOption.DoNotIncludeTests}).
 * 이름 기반 예외가 없다. 운영 클래스 이름이 무엇이든 이 허용 목록을 그대로 적용한다.
 * 테스트 의존은 {@link FoundationDynamoTestArchitectureTest}가 따로 본다.
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation", importOptions = ImportOption.DoNotIncludeTests.class)
class FoundationDynamoArchitectureTest {

    /** 운영 코드가 쓸 수 있는 의존. */
    private static final String[] PRODUCTION_APPROVED = {
            // JDK
            "java..",
            // 이 모듈 자신
            "com.ranikunlabs.platform.foundation.dynamo..",
            // 승인된 AWS SDK: DynamoDB 클라이언트·모델, 그리고 DynamoDB SDK가 끌어오는 공통 예외(SdkException)
            "software.amazon.awssdk.services.dynamodb..",
            "software.amazon.awssdk.core.exception.."
    };

    @ArchTest
    static final ArchRule productionDependsOnlyOnApprovedLibraries = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.dynamo..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(PRODUCTION_APPROVED)
            .because("foundation-dynamo must stay reusable: production code may use only the JDK, the DynamoDB SDK, and its own package");
}
