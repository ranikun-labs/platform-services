package com.ranikunlabs.platform.foundation.dynamo.architecture;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * foundation-dynamo 패키지는 허용 목록에 있는 의존만 가질 수 있다. 목록에 없는 의존(제품 패키지, 다른 프레임워크,
 * 우연히 classpath에 들어온 라이브러리 포함)은 모두 여기서 실패한다. 금지 목록(denylist)은 새 의존을 놓치므로 쓰지 않는다.
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation")
class FoundationDynamoArchitectureTest {

    @ArchTest
    static final ArchRule foundationDynamoDependsOnlyOnApprovedLibraries = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.dynamo..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(
                    // JDK
                    "java..",
                    // 이 모듈 자신
                    "com.ranikunlabs.platform.foundation.dynamo..",
                    // 승인된 AWS SDK: DynamoDB 클라이언트·모델, 그리고 DynamoDB SDK가 끌어오는 공통 예외(SdkException)
                    "software.amazon.awssdk.services.dynamodb..",
                    "software.amazon.awssdk.core.exception..",
                    // 테스트 scope에만 쓰는 승인 라이브러리. 운영 코드가 이들을 쓰면 안 되지만 한 규칙에서 구분하지 않는다.
                    "org.junit..",
                    "org.assertj..",
                    "org.mockito..",
                    "com.tngtech.archunit..")
            .because("foundation-dynamo must stay reusable: only JDK, the DynamoDB SDK, and its own package may be used");
}
