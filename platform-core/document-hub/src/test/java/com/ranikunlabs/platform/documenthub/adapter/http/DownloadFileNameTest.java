package com.ranikunlabs.platform.documenthub.adapter.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class DownloadFileNameTest {

    @ParameterizedTest
    @CsvSource(textBlock = """
            회의록,                회의록.md
            README.md,             README.md
            ../../etc/passwd,      etc passwd.md
            C:\\Windows\\a,        C Windows a.md
            ...,                   document.md
            ///,                   document.md
            .md,                   md.md
            .bashrc,               bashrc.md
            CON,                   _CON.md
            nul.txt,               _nul.txt.md
            console,               console.md
            """)
    void keepsOnlySafeCharacters(String title, String expected) {
        assertThat(DownloadFileName.of(title)).isEqualTo(expected);
    }

    /** 방향 문자를 남기면 "exe.md"처럼 보이는 가짜 확장자를 만들 수 있다. */
    @Test
    void removesControlAndDirectionCharacters() {
        assertThat(DownloadFileName.of("a\r\nSet-Cookie: x\u0000\u202Efdp\u2028b")).isEqualTo("a Set-Cookie  x fdp b.md");
    }

    @Test
    void cutsLongNamesBetweenCharacters() {
        for (String character : new String[] {"a", "가", "😀"}) {
            String name = DownloadFileName.of(character.repeat(200));
            assertThat(name.getBytes(StandardCharsets.UTF_8).length).isBetween(200, 203);
            assertThat(name.replace(character, "")).isEqualTo(".md");
        }
    }

    @Test
    void headerValueIsAsciiWithoutQuotesFromTheTitle() {
        String header = DownloadFileName.contentDisposition("보고서 '최종'*(1); filename=\"x.exe\"");
        assertThat(header).matches("attachment; filename=\"document\\.md\"; filename\\*=UTF-8''[A-Za-z0-9._%-]+");
    }
}
