package com.ranikunlabs.platform.identity.adapter.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 여러 어댑터가 함께 지켜야 하는 쓰기 규칙. 새 쓰기 경로가 규칙 없이 들어오면 실패한다(RPL-559).
 *
 * <p>모듈의 모든 소스를 글자로 읽는다. 갱신식은 한 문자열 안에서 규칙을 지켜야 하며, 나눠 쓰면 지켰더라도 실패한다(안전한 쪽).
 * 속성 이름을 실행 중에 만들어 쓰는 코드는 알아보지 못한다. 저장된 결과는 각 어댑터의 DynamoDB Local 시험이 확인한다.
 */
class DynamoWriteRulesTest {

    private static final Path MODULE = Path.of("src/main/java");
    /** 상태 행이 아니라 일반 로그인 세션 행의 updatedAt을 쓴다. 이 행에는 마이크로초 보조 값이 없다. */
    private static final Set<String> OTHER_ROWS = Set.of("DynamoTokenSessionAdapter.java");
    private static final Pattern LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");

    /** 상태 행의 초 단위 시각을 바꾸면 마이크로초 보조 값을 함께 지운다. */
    @Test
    void everyStatusUpdateRemovesTheStaleMicroseconds() throws IOException {
        Map<String, String> sources = sources();
        int updates = 0;
        for (Map.Entry<String, String> source : sources.entrySet()) {
            if (OTHER_ROWS.contains(source.getKey())) {
                continue;
            }
            assertThat(updatesKeepingMicros(source.getValue())).as(source.getKey()).isEmpty();
            updates += updatesOfUpdatedAt(source.getValue()).size();
        }
        assertThat(updates).as("검사한 갱신식").isGreaterThanOrEqualTo(10);
        assertThat(sources.keySet()).containsAll(OTHER_ROWS);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map.of(\"#u\", UPDATED_AT); x = \"SET #v = :v, #u = :now\";",
            "Map.of(\"#when\", \"updatedAt\"); x = \"SET #when = :at\";",
            "names.put(\"#t\", DynamoAccountStatusStoreAdapter.UPDATED_AT); x = \"SET #t=:next, #v = :v\";",
            "String TOUCHED = \"updatedAt\"; Map.of(\"#z\", TOUCHED); x = \"SET #z = if_not_exists(#z, :now)\";",
            "Map.of(\"#u\", UPDATED_AT, \"#um\", UPDATED_AT_MICROS); x = \"REMOVE #um SET #v = :v\"; x += \", #u = :now\";",
            "Map.of(\"#u\", UPDATED_AT, \"#other\", RESOLVED_AT); x = \"REMOVE #other SET #u = :now\";",
            "x = \"SET updatedAt = :now\";"})
    void theCheckFindsAnUpdateThatKeepsTheMicroseconds(String source) {
        assertThat(updatesKeepingMicros(source)).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Map.of(\"#u\", UPDATED_AT, \"#um\", UPDATED_AT_MICROS); x = \"REMOVE #um SET #u = :now\";",
            "Map.of(\"#t\", \"updatedAt\", \"#m\", \"updatedAtMicros\"); x = \"SET #t = :now REMOVE #a, #m\";",
            "Map.of(\"#u\", RESOLVED_AT); x = \"SET #u = :now\";"})
    void theCheckAcceptsAnUpdateThatRemovesThem(String source) {
        assertThat(updatesKeepingMicros(source)).isEmpty();
    }

    /** 감사 정렬 키는 {@link DynamoAuditKeys} 한 곳에서만 만든다. */
    @Test
    void auditSortKeysComeFromOnePlace() throws IOException {
        for (Map.Entry<String, String> source : sources().entrySet()) {
            boolean owner = source.getKey().equals("DynamoAuditKeys.java");
            assertThat(writesAuditKey(source.getValue())).as(source.getKey()).isEqualTo(owner);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"s(\"AUDIT#\" + now)", "\"AUDIT#%d#%s\".formatted(now, id)", "\"AUDIT\" + \"#\" + now",
            "String.join(\"#\", \"AUDIT\", now)", "s(DynamoAuditKeys.PREFIX + now)", "\"AUDIT%s\""})
    void theCheckFindsAnAuditKeyWrittenByHand(String source) {
        assertThat(writesAuditKey(source)).isTrue();
    }

    private static boolean writesAuditKey(String source) {
        return source.contains("DynamoAuditKeys.PREFIX")
                || literals(source).stream().anyMatch(literal -> literal.matches("AUDIT([^A-Za-z_].*)?"));
    }

    private static List<String> updatesKeepingMicros(String source) {
        Set<String> micros = aliases(source, "updatedAtMicros", "UPDATED_AT_MICROS");
        return updatesOfUpdatedAt(source).stream().filter(update -> micros.stream().noneMatch(alias ->
                Pattern.compile("REMOVE [^=:]*" + Pattern.quote(alias) + "(?![A-Za-z0-9_])").matcher(update).find())).toList();
    }

    /** updatedAt을 가리키는 별칭(이름은 무엇이든)에 값을 넣는 문자열. */
    private static List<String> updatesOfUpdatedAt(String source) {
        Set<String> aliases = aliases(source, "updatedAt", "UPDATED_AT");
        return literals(source).stream().filter(literal -> aliases.stream().anyMatch(alias ->
                Pattern.compile(Pattern.quote(alias) + "\\s*=").matcher(literal).find())).toList();
    }

    private static Set<String> aliases(String source, String attribute, String constant) {
        Set<String> values = new TreeSet<>(Set.of(Pattern.quote("\"" + attribute + "\""), "(?:\\w+\\.)*" + constant + "\\b"));
        Matcher constants = Pattern.compile("String\\s+(\\w+)\\s*=\\s*\"" + attribute + "\"").matcher(source);
        while (constants.find()) {
            values.add("(?:\\w+\\.)*" + constants.group(1) + "\\b");
        }
        Set<String> aliases = new TreeSet<>(Set.of(attribute));
        Matcher names = Pattern.compile("\"(#\\w+)\"\\s*,\\s*(?:" + String.join("|", values) + ")").matcher(source);
        while (names.find()) {
            aliases.add(names.group(1));
        }
        return aliases;
    }

    private static List<String> literals(String source) {
        List<String> literals = new ArrayList<>();
        Matcher matcher = LITERAL.matcher(source);
        while (matcher.find()) {
            literals.add(matcher.group(1));
        }
        return literals;
    }

    private static Map<String, String> sources() throws IOException {
        List<Path> files;
        try (Stream<Path> found = Files.walk(MODULE)) {
            files = found.filter(file -> file.toString().endsWith(".java")).toList();
        }
        Map<String, String> sources = new TreeMap<>();
        for (Path file : files) {
            String previous = sources.put(file.getFileName().toString(), Files.readString(file));
            assertThat(previous).as("같은 이름의 파일이 둘이면 하나를 놓친다: " + file).isNull();
        }
        assertThat(sources).containsKeys("DynamoAccountStatusStoreAdapter.java", "DynamoPasswordResetStore.java");
        return sources;
    }
}
