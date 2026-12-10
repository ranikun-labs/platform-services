package com.ranikunlabs.platform.identity.accountstatus;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** Boundary guards for RPL-447 and RPL-449. Paths are relative to the identity module directory. */
class AccountStatusArchitectureTest {

    private static final Path MAIN = Path.of("src/main/java/com/ranikunlabs/platform/identity");

    @Test
    void applicationLayerDoesNotDependOnAwsSdk() {
        ArchRule rule = noClasses()
                .that().resideInAnyPackage(
                        "com.ranikunlabs.platform.identity.application..",
                        "com.ranikunlabs.platform.identity.core..")
                .should().dependOnClassesThat().resideInAPackage("software.amazon..");
        rule.check(new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.ranikunlabs.platform.identity"));
    }

    @Test
    void coreNeverTouchesTheOAuthStateTable() throws IOException {
        for (Path file : javaFiles(MAIN.resolve("application/accountstatus"),
                MAIN.resolve("application/handoff"),
                MAIN.resolve("application/port/accountstatus"),
                MAIN.resolve("application/port/handoff"),
                MAIN.resolve("adapter/dynamodb"))) {
            String source = Files.readString(file);
            assertThat(source).as(file.toString()).doesNotContain("oauth-state").doesNotContain("oauth_state");
        }
    }

    @Test
    void accountStatusMirrorAdapterNeverWritesTtl() throws IOException {
        String source = Files.readString(MAIN.resolve("adapter/dynamodb/DynamoAccountStatusMirrorAdapter.java"));
        assertThat(source).doesNotContain("\"ttl\"");
    }

    @Test
    void productLogoutPathDoesNotReferenceMcpMarkersOrMirror() throws IOException {
        // Logout revokes product refresh sessions only. The MCP marker is written only on block (contract §3.5).
        for (Path file : javaFiles(MAIN.resolve("application"))) {
            if (!file.getFileName().toString().equals("AuthServiceImpl.java")) {
                continue;
            }
            String source = Files.readString(file);
            assertThat(source).doesNotContain("mcpRevokedAfter").doesNotContain("AccountStatusMirrorPort");
        }
    }

    private static java.util.List<Path> javaFiles(Path... directories) throws IOException {
        java.util.List<Path> files = new java.util.ArrayList<>();
        for (Path directory : directories) {
            if (!Files.exists(directory)) {
                continue;
            }
            try (var stream = Files.walk(directory)) {
                stream.filter(p -> p.toString().endsWith(".java")).forEach(files::add);
            }
        }
        return files;
    }
}
