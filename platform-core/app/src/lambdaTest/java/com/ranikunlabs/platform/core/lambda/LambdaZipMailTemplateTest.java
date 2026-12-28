package com.ranikunlabs.platform.core.lambda;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제로 만든 Lambda 묶음 안에 메일 서식 파일이 들어 있는지 확인한다. */
class LambdaZipMailTemplateTest {

    @Test
    void theIdentityJarInTheZipCarriesTheMailFiles() throws Exception {
        List<String> files = new ArrayList<>();
        try (ZipFile zip = new ZipFile(System.getProperty("platform.lambda.zip"))) {
            for (ZipEntry jar : zip.stream().filter(entry -> entry.getName().matches("lib/identity[^/]*\\.jar")).toList()) {
                try (InputStream in = zip.getInputStream(jar); ZipInputStream content = new ZipInputStream(in)) {
                    for (ZipEntry entry = content.getNextEntry(); entry != null; entry = content.getNextEntry()) {
                        files.add(entry.getName());
                    }
                }
            }
        }
        assertThat(files).contains("devai-mail/verify-code-ko.html", "devai-mail/verify-code-ko-noart.html",
                "devai-mail/verify-code-ko.txt", "devai-mail/devai-verify.png",
                "devai-mail/password-reset-ko.html", "devai-mail/password-reset-ko.txt",
                "devai-mail/password-reset-email-ko.html", "devai-mail/password-reset-email-ko.txt",
                "devai-mail/password-changed-ko.html", "devai-mail/password-changed-ko.txt",
                "devai-mail/google-notice-ko.html", "devai-mail/google-notice-ko.txt",
                "devai-mail/connect-code-ko.html", "devai-mail/connect-code-ko.txt");
    }
}
