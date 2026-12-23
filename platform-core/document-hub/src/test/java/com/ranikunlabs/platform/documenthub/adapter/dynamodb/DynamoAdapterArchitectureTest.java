package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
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

    @ArchTest
    static final ArchRule onlyThisAdapterUsesTheAwsSdk = noClasses().that().resideOutsideOfPackage(ADAPTER)
            .should().dependOnClassesThat().resideInAPackage("software.amazon.awssdk..");

    @ArchTest
    static final ArchRule nothingIsRegisteredAsABean = noClasses().that().resideInAPackage(ADAPTER)
            .should().dependOnClassesThat().resideInAPackage("org.springframework..");

    /** 쓰기가 없는 저장소가 연결되면 저장된 것처럼 보인다. 쓰기까지 갖춘 구현을 넣을 때 이 규칙을 지운다. */
    @ArchTest
    static final ArchRule thereIsNoStoreYet = noClasses().should().implement(DocumentHubStore.class);

    /** 표 전체를 훑는 호출과 아직 만들지 않은 쓰기가 섞이지 않게 한다. */
    @ArchTest
    static final ArchRule onlyKeyedReadsAreCalled = noClasses().should().callMethodWhere(
            DescribedPredicate.describe("a DynamoDB call other than the three keyed reads",
                    call -> call.getTargetOwner().isAssignableTo(DynamoDbClient.class)
                            && !List.of("query", "getItem", "batchGetItem").contains(call.getName())));

    @Test
    void everyReadRequiresAnAccount() {
        List<Method> reads = Stream.of(DocumentHubItemReader.class.getDeclaredMethods())
                .filter(method -> !Modifier.isPrivate(method.getModifiers()) && !method.isSynthetic()).toList();
        assertThat(reads).hasSize(4)
                .allSatisfy(method -> assertThat(method.getParameterTypes()[0]).isEqualTo(AccountId.class));
    }
}
