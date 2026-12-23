package com.ranikunlabs.platform.identity.adapter.dynamodb;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 여러 어댑터가 함께 지켜야 하는 쓰기 규칙. 새 쓰기 경로가 규칙 없이 들어오면 실패한다(RPL-559). */
class DynamoWriteRulesTest {

    private static final Path ADAPTERS = Path.of("src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb");

    /** 상태 행의 초 단위 시각(#u)을 바꾸면 마이크로초 보조 값(#um)을 함께 지운다. */
    @Test
    void everyStatusUpdateRemovesTheStaleMicroseconds() throws IOException {
        List<String> updates = lines().filter(line -> line.contains("#u = :now")).toList();

        assertThat(updates).hasSizeGreaterThanOrEqualTo(10).allSatisfy(line -> assertThat(line).contains("REMOVE #um "));
    }

    /** 감사 정렬 키는 {@link DynamoAuditKeys} 한 곳에서만 만든다. */
    @Test
    void auditSortKeysComeFromOnePlace() throws IOException {
        assertThat(lines().filter(line -> line.contains("\"AUDIT#"))).singleElement()
                .satisfies(line -> assertThat(line).contains("String PREFIX"));
    }

    private static Stream<String> lines() throws IOException {
        List<Path> files;
        try (Stream<Path> found = Files.list(ADAPTERS)) {
            files = found.filter(file -> file.toString().endsWith(".java")).sorted().toList();
        }
        assertThat(files).isNotEmpty();
        Stream<String> lines = Stream.empty();
        for (Path file : files) {
            lines = Stream.concat(lines, Files.readAllLines(file).stream());
        }
        return lines;
    }
}
