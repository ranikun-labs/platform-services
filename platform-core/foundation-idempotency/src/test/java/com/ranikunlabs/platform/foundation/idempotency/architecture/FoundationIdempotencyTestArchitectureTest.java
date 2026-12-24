package com.ranikunlabs.platform.foundation.idempotency.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * 시험 클래스(src/test, testFixtures의 TCK)의 의존 경계. 참조 구현은 DynamoTransactions(foundation-dynamo)와
 * DynamoDB SDK·JDBC(java.sql)를 쓸 수 있다. Spring·JPA·Flyway는 쓸 수 없다(TCK는 저장소 중립 예외만 단언한다).
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation.idempotency",
        importOptions = ImportOption.OnlyIncludeTests.class)
class FoundationIdempotencyTestArchitectureTest {

    private static final String[] TEST_ALLOWED = {
            "java..",
            "com.ranikunlabs.platform.foundation.idempotency..",
            // 참조 구현이 재사용하는 공통 DynamoDB 트랜잭션 헬퍼(foundation-dynamo)
            "com.ranikunlabs.platform.foundation.dynamo..",
            "software.amazon.awssdk.services.dynamodb..",
            "software.amazon.awssdk.core.exception..",
            "software.amazon.awssdk.auth..",
            "software.amazon.awssdk.regions..",
            "org.junit..",
            "org.assertj..",
            "com.tngtech.archunit..",
            "org.testcontainers..",
            "org.postgresql.."
    };

    @ArchTest
    static final ArchRule testsDependOnlyOnApprovedTestLibraries = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.idempotency..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(TEST_ALLOWED)
            .because("foundation-idempotency tests may use only JDK, the shared DynamoDB helper, DynamoDB SDK, JUnit/AssertJ and Testcontainers");
}
