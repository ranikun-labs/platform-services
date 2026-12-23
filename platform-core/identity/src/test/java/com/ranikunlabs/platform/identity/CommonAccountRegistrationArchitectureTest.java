package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 규칙: 가입할 때 동의가 필수인 Dev AI 코드는 동의 없는 계정 생성을 참조하지 않는다(인증 계약 부록 R.5). */
class CommonAccountRegistrationArchitectureTest {

    private static final Path MAIN = Path.of("src/main/java/com/ranikunlabs/platform/identity");

    @Test
    void devAiCodeNeverReferencesTheConsentFreeRegistration() throws IOException {
        List<Path> devAi;
        try (var files = Files.walk(MAIN)) {
            devAi = files.filter(file -> file.toString().endsWith(".java"))
                    .filter(file -> file.toString().contains("/devai/") || file.getFileName().toString().startsWith("DevAi"))
                    .toList();
        }

        assertThat(devAi).extracting(file -> file.getFileName().toString())
                .contains("DevAiSignupService.java", "GoogleSignupService.java", "DevAiAuthConfiguration.java");
        for (Path file : devAi) {
            assertThat(Files.readString(file)).as(file.toString())
                    .doesNotContain("CommonAccountRegistrationPort", "registerCommon", "NewCommonAccount");
        }
    }
}
