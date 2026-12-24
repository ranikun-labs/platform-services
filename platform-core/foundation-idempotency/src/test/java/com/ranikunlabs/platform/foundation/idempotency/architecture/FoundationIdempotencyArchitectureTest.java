package com.ranikunlabs.platform.foundation.idempotency.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 운영 코드(src/main)의 의존 경계. JDK와 이 모듈 자신만 쓸 수 있다. 저장소 중립 계약이어야 하므로
 * SDK·Spring·JDBC 타입은 운영 코드에 들어올 수 없다. 테스트 클래스는 여기서 가져오지 않는다.
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation.idempotency",
        importOptions = ImportOption.DoNotIncludeTests.class)
class FoundationIdempotencyArchitectureTest {

    private static final String[] PRODUCTION_APPROVED = {
            "java..",
            "com.ranikunlabs.platform.foundation.idempotency.."
    };

    @ArchTest
    static final ArchRule productionDependsOnlyOnJdkAndOwnPackage = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.idempotency..")
            .and()
            .resideOutsideOfPackage("com.ranikunlabs.platform.foundation.idempotency.testkit..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(PRODUCTION_APPROVED)
            .because("foundation-idempotency production contract must stay storage-neutral: JDK and its own package only");
}
