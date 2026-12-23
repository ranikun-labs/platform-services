package com.ranikunlabs.platform.identity.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 저장 코드가 쓰는 DynamoDB 키가 {@link IdentityItemKind}에 모두 있는지 대조한다(RPL-562).
 *
 * <p>이 모듈의 컴파일된 클래스 중 DynamoDB 항목 API를 참조하는 클래스와, 그 클래스와 같은 패키지에 있는 모든 클래스(키만 만드는
 * 도우미 포함)의 문자열 상수를 읽는다. 어댑터 목록을 적어 두지 않으므로 새 어댑터도 대상이 된다. 키처럼 생긴 상수는 분류표에 있거나 {@link #NOT_KEYS}에 있어야 한다.
 *
 * <p>이 시험이 실패하면: 새 항목 종류면 IdentityItemKind에 처리 방식과 사유를 정해 추가한다. 키가 아니면 NOT_KEYS에 추가한다.
 *
 * <p>한계: 다른 모듈이 쓰는 키, 항목 API를 쓰는 클래스가 없는 패키지에서 만든 키, 실행 중에 만들어지는 키, {@code #} 없이 소문자로 된 정렬 키는 찾지 못한다. 아는 조각끼리의
 * 새 조합(예: 아는 파티션 키에 다른 종류의 정렬 키)도 구분하지 못한다. 그런 항목도 역변환에서는 UNKNOWN이라 전체가 실패한다.
 */
class IdentityItemKindCoverageTest {

    /** 항목을 읽거나 쓰는 코드는 이 타입 중 하나를 반드시 참조한다. 클라이언트만 넘기는 설정 클래스는 대상이 아니다. */
    private static final Set<String> ITEM_API = Set.of(
            "software/amazon/awssdk/services/dynamodb/model/", "software/amazon/awssdk/enhanced/dynamodb/");
    /** {@code 이름#...} 모양이거나, 전부 대문자인 한 단어. */
    private static final Pattern KEY_LIKE = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*#.*|[A-Z][A-Z0-9_-]+", Pattern.DOTALL);

    /** 키처럼 생겼지만 속성 값·감사 동작·오류 이름인 상수. */
    private static final Set<String> NOT_KEYS = Set.of(
            "ACTIVE", "INACTIVE", "GRANTED", "REVOKED",
            "REGISTER", "EMAIL_VERIFIED", "DEV_AI_GOOGLE_SIGNUP", "DEV_AI_GOOGLE_PENDING_TAKEOVER",
            "DEV_AI_GRANT", "ACCOUNT_DENIED", "FAMILY_STATE", "CONCURRENT_LOSER", "REUSE", "SHA-256",
            // dev의 가입 자격 부여(RPL-446)가 감사 사유로 쓰는 값이다. 이 브랜치의 기준에는 아직 없다.
            "OPEN_BETA_AUTO_GRANT", "FINANCE_ENTITLEMENT_GRANT");

    @Test
    void 저장_코드의_모든_키가_분류표에_있다() throws IOException {
        assertThat(missing(IdentityItemKind.knownKeyParts())).isEmpty();
    }

    /** 대조가 실제로 동작하는지 본다: 저장 코드가 쓰는 조각을 하나라도 빼면 그 조각을 찾아낸다. */
    @ParameterizedTest
    @ValueSource(strings = {"ACCT#", "EMAIL#", "LOGIN#", "EXT#", "LOGINFAIL-ANON#", "GSESS#", "GSESS_TOKEN#", "RT#", "CONSENT#",
            "OAUTHSTATE#", "RL#", "REVOKE_PENDING#", "AUDIT#", "RFAM#", "PROFILE", "CRED#PASSWORD", "OWNER", "EMAILCODE",
            "CODEATTEMPTS", "LOGINFAIL", "SESSION", "TOKEN", "STATE", "COUNT", "REVOKE"})
    void 분류표에서_하나를_빼면_찾아낸다(String part) throws IOException {
        Set<String> without = new HashSet<>(IdentityItemKind.knownKeyParts());
        assertThat(without.remove(part)).isTrue();

        Map<String, Set<String>> found = missing(without);
        found.keySet().removeAll(missing(IdentityItemKind.knownKeyParts()).keySet());
        assertThat(found).isNotEmpty().allSatisfy((constant, classes) -> assertThat(constant).startsWith(part));
    }

    /** 분류표에 없는 상수와 그 상수를 쓰는 클래스. */
    private static Map<String, Set<String>> missing(Set<String> known) throws IOException {
        Map<String, Set<String>> missing = new TreeMap<>();
        Map<Path, Constants> classes = new TreeMap<>();
        Set<Path> packages = new HashSet<>();
        for (Path file : classFiles()) {
            Constants constants = Constants.read(Files.readAllBytes(file));
            classes.put(file, constants);
            if (constants.referencesDynamo()) {
                packages.add(file.getParent());
            }
        }
        assertThat(packages).isNotEmpty();
        for (Path file : classes.keySet()) {
            if (!packages.contains(file.getParent())) {
                continue;
            }
            for (String constant : classes.get(file).strings()) {
                if (KEY_LIKE.matcher(constant).matches() && !NOT_KEYS.contains(constant) && !isKnown(constant, known)) {
                    missing.computeIfAbsent(constant, unused -> new TreeSet<>()).add(file.getFileName().toString());
                }
            }
        }
        return missing;
    }

    private static boolean isKnown(String constant, Set<String> known) {
        return known.contains(constant)
                || known.stream().anyMatch(part -> part.endsWith("#") && constant.startsWith(part));
    }

    private static Set<Path> classFiles() throws IOException {
        Path root;
        try {
            root = Path.of(IdentityItemKind.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException broken) {
            throw new IOException(broken);
        }
        try (Stream<Path> files = Files.walk(root)) {
            Set<Path> found = new TreeSet<>(files.filter(f -> f.toString().endsWith(".class")).toList());
            assertThat(found).isNotEmpty();
            return found;
        }
    }

    /** 클래스 파일의 상수 풀(JVMS §4.4)에서 문자열 상수와 SDK 참조 여부만 읽는다. 문자열 연결의 틀도 문자열 상수로 들어 있다. */
    private record Constants(Set<String> strings, boolean referencesDynamo) {

        static Constants read(byte[] classFile) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(classFile));
            in.skipBytes(8);
            int size = in.readUnsignedShort();
            String[] texts = new String[size];
            Set<Integer> stringIndexes = new HashSet<>();
            for (int i = 1; i < size; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> texts[i] = in.readUTF();
                    case 8 -> stringIndexes.add(in.readUnsignedShort());
                    case 7, 16, 19, 20 -> in.skipBytes(2);
                    case 15 -> in.skipBytes(3);
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.skipBytes(4);
                    case 5, 6 -> {
                        in.skipBytes(8);
                        i++;
                    }
                    default -> throw new IOException("unknown constant pool tag " + tag);
                }
            }
            Set<String> strings = new TreeSet<>();
            stringIndexes.forEach(index -> strings.add(texts[index]));
            boolean dynamo = Stream.of(texts).anyMatch(text -> text != null && ITEM_API.stream().anyMatch(text::contains));
            return new Constants(strings, dynamo);
        }
    }
}
