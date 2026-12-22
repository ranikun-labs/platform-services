package com.ranikunlabs.platform.foundation.outbox.architecture;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

/**
 * foundation-outbox는 JDK, 승인된 DynamoDB SDK, foundation-dynamo, 자기 패키지만 의존할 수 있다.
 * 제품 패키지·다른 프레임워크·우연히 들어온 라이브러리는 여기서 실패한다.
 */
@AnalyzeClasses(packages = "com.ranikunlabs.platform.foundation")
class FoundationOutboxArchitectureTest {

    private static final String[] APPROVED = {
            "java..",
            "com.ranikunlabs.platform.foundation.outbox..",
            // foundation-dynamo의 공개 타입(트랜잭션 헬퍼·예외)만 쓴다.
            "com.ranikunlabs.platform.foundation.dynamo..",
            "software.amazon.awssdk.services.dynamodb..",
            "software.amazon.awssdk.core.exception..",
            "org.junit..",
            "org.assertj..",
            "org.mockito..",
            "com.tngtech.archunit..",
            "org.testcontainers..",
            "software.amazon.awssdk.auth..",
            "software.amazon.awssdk.regions.."
    };

    @ArchTest
    static final ArchRule outboxDependsOnlyOnApprovedLibraries = classes()
            .that()
            .resideInAPackage("com.ranikunlabs.platform.foundation.outbox..")
            .should()
            .onlyDependOnClassesThat()
            .resideInAnyPackage(APPROVED)
            .because("foundation-outbox must stay storage-neutral and reusable; no product or framework dependency");
}
