package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

@AnalyzeClasses(packages = "com.ranikunlabs.platform.documenthub", importOptions = ImportOption.DoNotIncludeTests.class)
class DynamoAdapterArchitectureTest {

    private static final String ADAPTER = "com.ranikunlabs.platform.documenthub.adapter.dynamodb..";

    /** Identity를 부르는 어댑터. Lambda 호출만 쓰고 표에는 닿지 않는다. */
    private static final String IDENTITY_ADAPTER = "com.ranikunlabs.platform.documenthub.adapter.identity..";

    @ArchTest
    static final ArchRule onlyTheAwsAdaptersUseTheAwsSdk = noClasses().that()
            .resideOutsideOfPackages(ADAPTER, IDENTITY_ADAPTER)
            .should().dependOnClassesThat().resideInAPackage("software.amazon.awssdk..");

    @ArchTest
    static final ArchRule theIdentityAdapterDoesNotTouchTheTable = noClasses().that().resideInAPackage(IDENTITY_ADAPTER)
            .should().dependOnClassesThat().resideInAnyPackage("software.amazon.awssdk.services.dynamodb..", ADAPTER);

    @ArchTest
    static final ArchRule nothingIsRegisteredAsABean = noClasses().that().resideInAPackage(ADAPTER)
            .should().dependOnClassesThat().resideInAPackage("org.springframework..");

    /** 표 전체를 훑는 호출과, 조건을 묶지 못하는 쓰기를 막는다. 거래는 공통 모듈이 보낸다. */
    @ArchTest
    static final ArchRule onlyKeyedReadsAndTheFirstUsageItemAreDirectCalls = noClasses().that()
            .doNotBelongToAnyOf(DynamoRequestLimiter.class).should().callMethodWhere(
            DescribedPredicate.describe("a DynamoDB call other than keyed reads and putItem",
                    call -> call.getTargetOwner().isAssignableTo(DynamoDbClient.class)
                            && !List.of("query", "getItem", "batchGetItem", "putItem").contains(call.getName())));

    /** 요청 횟수는 항목 하나짜리 조건부 갱신으로만 센다. */
    @ArchTest
    static final ArchRule requestsAreCountedOnlyWithUpdates = noClasses().that()
            .belongToAnyOf(DynamoRequestLimiter.class).should().callMethodWhere(
                    DescribedPredicate.describe("a DynamoDB call other than updateItem",
                            call -> call.getTargetOwner().isAssignableTo(DynamoDbClient.class)
                                    && !call.getName().equals("updateItem")));

    @Test
    void everyReadRequiresAnAccount() {
        List<Method> reads = Stream.of(DocumentHubItemReader.class.getDeclaredMethods())
                .filter(method -> !Modifier.isPrivate(method.getModifiers()) && !method.isSynthetic()).toList();
        assertThat(reads).hasSize(9)
                .allSatisfy(method -> assertThat(method.getParameterTypes()[0]).isEqualTo(AccountId.class));
    }
}
