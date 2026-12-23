package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 규칙: 동의 없는 계정 생성은 정해진 곳에서만 쓴다(인증 계약 부록 R.5). 가입할 때 동의가 필수인 Dev AI 코드는 목록에 넣을 수 없다(MUST NOT).
 * 새로 쓰는 곳이 생기면 이 시험이 실패한다. 그때 그 제품이 동의를 언제 받는지 확인하고 목록에 더한다.
 */
class CommonAccountRegistrationArchitectureTest {

    private static final Pattern USE = Pattern.compile("CommonAccountRegistrationPort|registerCommon|NewCommonAccount",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> ALLOWED = Set.of(
            "CommonAccountRegistrationPort.java",
            "DynamoAccountRegistrationAdapter.java",
            "IdentityDynamoStoreConfiguration.java",
            "FinanceVerifiedSignupConfiguration.java",
            "FinanceVerifiedSignupService.java");

    @Test
    void onlyTheListedCodeUsesTheConsentFreeRegistration() throws IOException {
        List<Path> main;
        // 이 모듈뿐 아니라 이 모듈을 쓰는 다른 모듈도 본다.
        try (var files = Files.walk(Path.of(".."))) {
            main = files.filter(file -> file.toString().replace('\\', '/').contains("/src/main/"))
                    .filter(file -> file.toString().matches(".*\\.(java|kt)")).toList();
        }

        Set<String> users = new TreeSet<>();
        for (Path file : main) {
            if (USE.matcher(Files.readString(file)).find()) {
                users.add(file.getFileName().toString());
            }
        }
        assertThat(users).containsExactlyInAnyOrderElementsOf(ALLOWED);
        assertThat(ALLOWED).noneMatch(name -> name.startsWith("DevAi") || name.startsWith("Google"));
    }
}
