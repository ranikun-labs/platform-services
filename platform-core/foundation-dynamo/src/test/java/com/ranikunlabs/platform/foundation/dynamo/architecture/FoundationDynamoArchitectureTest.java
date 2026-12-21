package com.ranikunlabs.platform.foundation.dynamo.architecture;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 공통 모듈은 제품(feature) 패키지에 의존하지 않는다. 의존 방향 위반은 여기서 실패한다. */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation")
class FoundationDynamoArchitectureTest {

    @ArchTest
    static final ArchRule foundationDoesNotDependOnProducts = noClasses()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "com.ranikunlabs.platform.identity..",
                    "com.ranikunlabs.platform.sharedai..",
                    "com.ranikunlabs.platform.sharedaudit..",
                    "com.ranikunlabs.platform.core..")
            .because("Foundation modules must stay reusable and must not depend on product or feature modules");
}
