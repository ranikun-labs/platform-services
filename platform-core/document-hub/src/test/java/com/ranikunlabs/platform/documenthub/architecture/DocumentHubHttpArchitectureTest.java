package com.ranikunlabs.platform.documenthub.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

@AnalyzeClasses(packages = "com.ranikunlabs.platform.documenthub", importOptions = ImportOption.DoNotIncludeTests.class)
class DocumentHubHttpArchitectureTest {

    private static final String ROOT = "com.ranikunlabs.platform.documenthub";

    /** 웹 진입은 서비스만 부른다. 저장소를 직접 쓰면 용량과 권한 규칙을 건너뛴다. */
    @ArchTest
    static final ArchRule httpDoesNotUseTheStore = noClasses().that().resideInAPackage(ROOT + ".adapter.http..")
            .should().dependOnClassesThat().haveSimpleName("DocumentHubStore");

    @ArchTest
    static final ArchRule httpUsesOnlyWebLibrariesAndTheHub = classes().that()
            .resideInAPackage(ROOT + ".adapter.http..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("java..", "jakarta.servlet..",
                    "org.springframework.http..", "org.springframework.web.bind.annotation..", "org.slf4j..",
                    "tools.jackson..", "com.fasterxml.jackson.annotation..", ROOT + ".domain..",
                    ROOT + ".application..", ROOT + ".adapter.http..",
                    ROOT + ".adapter.json..");

    /** AI 진입도 서비스만 부른다. AWS와 웹 라이브러리는 쓰지 않는다. */
    @ArchTest
    static final ArchRule aiEntryUsesOnlyJsonAndTheServices = classes().that()
            .resideInAnyPackage(ROOT + ".adapter.ai..", ROOT + ".adapter.json..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("java..", "org.slf4j..", "tools.jackson..",
                    "com.fasterxml.jackson.annotation..", ROOT + ".domain..", ROOT + ".application..",
                    ROOT + ".adapter.ai..", ROOT + ".adapter.json..");

    @ArchTest
    static final ArchRule aiEntryDoesNotUseTheStore = noClasses().that().resideInAPackage(ROOT + ".adapter.ai..")
            .should().dependOnClassesThat().haveSimpleName("DocumentHubStore");

    /** 연결은 별도 작업에서 한다. 그때까지 이 모듈은 스스로 등록할 설정을 갖지 않는다. */
    @ArchTest
    static final ArchRule nothingRegistersItself = noClasses().should().beAnnotatedWith(Configuration.class);

    @ArchTest
    static final ArchRule nothingDeclaresBeans = noMethods().should().beAnnotatedWith(Bean.class);
}
