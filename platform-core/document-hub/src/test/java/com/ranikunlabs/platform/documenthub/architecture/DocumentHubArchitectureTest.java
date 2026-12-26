package com.ranikunlabs.platform.documenthub.architecture;

import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.CreateCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.CreateDocumentCommand;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.RenameCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.UpdateDocumentCommand;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

@AnalyzeClasses(packages = "com.ranikunlabs.platform.documenthub", importOptions = ImportOption.DoNotIncludeTests.class)
class DocumentHubArchitectureTest {

    private static final String ROOT = "com.ranikunlabs.platform.documenthub";

    /** 금지 목록이 아니라 허용 목록이다. Spring, AWS SDK, 다른 모듈은 모두 막힌다. */
    @ArchTest
    static final ArchRule domainUsesOnlyTheJdk = classes().that().resideInAPackage(ROOT + ".domain..")
            .should().onlyDependOnClassesThat().resideInAnyPackage("java..", ROOT + ".domain..");

    @ArchTest
    static final ArchRule applicationUsesOnlyTheJdkAndDomain = classes().that()
            .resideInAPackage(ROOT + ".application..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("java..", ROOT + ".domain..", ROOT + ".application..");

    @ArchTest
    static final ArchRule portDoesNotKnowTheServices = classes().that()
            .resideInAPackage(ROOT + ".application.port..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("java..", ROOT + ".domain..", ROOT + ".application.port..");

    @Test
    void everyServiceAndStoreCallRequiresAnAccount() {
        List<Class<?>> commands = List.of(CreateCategoryCommand.class, RenameCategoryCommand.class,
                CreateDocumentCommand.class, UpdateDocumentCommand.class);
        assertThat(commands).allSatisfy(command ->
                assertThat(command.getRecordComponents()[0].getType()).isEqualTo(AccountId.class));

        List<Method> calls = Stream.of(CategoryService.class, DocumentService.class, SearchService.class,
                        UsageService.class, DocumentHubStore.class)
                .flatMap(type -> Stream.of(type.getDeclaredMethods()))
                .filter(method -> Modifier.isPublic(method.getModifiers()) && !method.isSynthetic())
                .toList();
        assertThat(calls).hasSizeGreaterThanOrEqualTo(20).allSatisfy(method -> {
            Class<?> first = method.getParameterTypes()[0];
            assertThat(first == AccountId.class || commands.contains(first)).as(method.toString()).isTrue();
        });
    }

    /**
     * 메모리 저장소는 시험 전용이다. 앱 본체(PlatformCoreApplication, 로그인 Lambda)에는 문서 허브가 들어가지 않는다.
     * 예외는 문서 허브만 담는 Lambda 실행 단위(RPL-633)의 두 소스 폴더뿐이다. 그 폴더는 앱 본체와 섞이지 않는지 따로 확인한다.
     */
    @Test
    void nothingIsWiredIntoTheRunningApplication() throws IOException {
        Path root = Path.of(System.getProperty("platformCoreRoot"));
        assertThat(files(root.resolve("document-hub/src/main")))
                .isNotEmpty()
                .allMatch(file -> file.toString().endsWith(".java"))
                .noneMatch(file -> file.getFileName().toString().contains("InMemory"));
        List<Path> unit = List.of(
                root.resolve("app/src/main/java/com/ranikunlabs/platform/executionunit/documenthub"),
                root.resolve("app/src/lambda/java/com/ranikunlabs/platform/executionunit/documenthub"));
        for (String sources : List.of("app/src/main", "app/src/lambda")) {
            for (Path file : files(root.resolve(sources))) {
                if (unit.stream().anyMatch(file::startsWith)) {
                    continue;
                }
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
                        .as(file.toString()).doesNotContain("documenthub");
            }
        }
        for (Path directory : unit) {
            for (Path file : files(directory)) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
                        .as(file.toString())
                        .doesNotContain("com.ranikunlabs.platform.core")
                        .doesNotContain("com.ranikunlabs.platform.identity.")
                        .doesNotContain("com.ranikunlabs.platform.sharedai");
            }
        }
    }

    private static List<Path> files(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).toList();
        }
    }
}
