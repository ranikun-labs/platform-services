package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.adapter.devai.LegalPolicyFile;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.core.TermsCatalog.Check;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 카탈로그 방식(RPL-393): 파일 형식 거부, 설정 선택, 시행 시각 전환, 처리방침 자동 전환, 해시. 시험용 목록만 쓴다. */
class TermsCatalogLegalPolicyTest {

    private static final String H1 = "a".repeat(64);
    private static final String H2 = "b".repeat(64);
    private static final String H3 = "c".repeat(64);
    private static final String H4 = "d".repeat(64);

    /** 약관 1.0(재동의), 1.1(고지). 처리방침 1.1, 1.2. 1.1 약관과 1.2 처리방침은 2026-03-01 00:00 KST부터다. */
    private static final String VALID = "{\"documents\":["
            + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1)
            + "," + doc("terms", "1.1", "2026-03-01T00:00:00+09:00", false, H2)
            + "," + doc("privacy", "1.1", "2026-01-01T00:00:00+09:00", false, H3)
            + "," + doc("privacy", "1.2", "2026-03-01T00:00:00+09:00", false, H4)
            + "]}";

    private static final Instant BEFORE_SWITCH = Instant.parse("2026-02-28T14:59:59Z"); // 2026-02-28 23:59:59 KST
    private static final Instant SWITCH = Instant.parse("2026-02-28T15:00:00Z");        // 2026-03-01 00:00:00 KST

    @Test
    void validFileLoadsAndSwitchesAtTheEffectiveInstantWithoutRestart() {
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        assertThat(catalog.isCatalog()).isTrue();
        assertThat(catalog.current(BEFORE_SWITCH).orElseThrow().version()).isEqualTo("1.0");
        assertThat(catalog.current(SWITCH).orElseThrow().version()).isEqualTo("1.1");
        assertThat(catalog.privacyCurrent(BEFORE_SWITCH).orElseThrow().version()).isEqualTo("1.1");
        assertThat(catalog.privacyCurrent(SWITCH).orElseThrow().version()).isEqualTo("1.2");
    }

    @Test
    void privacyNoticeAutoSwitchTurnsOldScreensAwayAtTheSameInstant() {
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        // 1.1 화면은 전환 직전까지 통과하고, 전환 순간부터 409(TERMS_CHANGED)다.
        assertThat(catalog.checkSignup(true, true, "1.0", "1.1", BEFORE_SWITCH)).isEqualTo(Check.ACCEPTED);
        // 2026-03-01 전환 순간: 약관 1.1과 처리방침 1.2가 함께 시행된다. 옛 처리방침 1.1 화면은 409(TERMS_CHANGED)다.
        assertThat(catalog.checkSignup(true, true, "1.1", "1.1", SWITCH)).isEqualTo(Check.TERMS_CHANGED);
        assertThat(catalog.checkSignup(true, true, "1.1", "1.2", SWITCH)).isEqualTo(Check.ACCEPTED);
        // 고지 버전을 보내지 않던 옛 화면(1.0으로 본다)도 전환 뒤에는 막힌다.
        assertThat(catalog.checkSignup(true, true, "1.1", TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION, SWITCH)).isEqualTo(Check.TERMS_CHANGED);
    }

    @Test
    void reagreementJudgmentFollowsTheSameInstantAndStillValidRules() {
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        assertThat(catalog.check(true, true, "1.0", BEFORE_SWITCH)).isEqualTo(Check.ACCEPTED);
        assertThat(catalog.check(true, true, "1.0", SWITCH)).isEqualTo(Check.TERMS_CHANGED);
        // 재동의 기준은 1.0이고, 1.0 이후 1.1까지 유효하다.
        assertThat(catalog.stillValid(SWITCH)).extracting(TermsCatalog.Version::version).containsExactly("1.0", "1.1");
        assertThat(catalog.stillValid(BEFORE_SWITCH)).extracting(TermsCatalog.Version::version).containsExactly("1.0");
    }

    @Test
    void noCurrentDocumentOrNoticeIsUnavailableNotAccepted() {
        String future = "{\"documents\":["
                + doc("terms", "1.0", "2027-01-01T00:00:00+09:00", true, H1) + ","
                + doc("privacy", "1.0", "2027-01-01T00:00:00+09:00", false, H3) + "]}";
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(future));
        assertThat(catalog.checkSignup(true, true, "1.0", "1.0", BEFORE_SWITCH)).isEqualTo(Check.UNAVAILABLE);
        assertThat(catalog.check(true, true, "1.0", BEFORE_SWITCH)).isEqualTo(Check.UNAVAILABLE);
    }

    @Test
    void documentHashesAreServerValuesAndMissingOnesAreEmpty() {
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        assertThat(catalog.termsSha256("1.1")).contains(H2);
        assertThat(catalog.privacySha256("1.2")).contains(H4);
        assertThat(catalog.termsSha256("9.9")).isEmpty();
        assertThat(TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0").termsSha256("1.0")).isEmpty();
        assertThat(TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0").privacySha256("1.0")).isEmpty();
    }

    @Test
    void upcomingListsOnlyDocumentsNotYetInEffect() {
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(VALID));
        assertThat(catalog.termsUpcoming(BEFORE_SWITCH)).extracting(TermsCatalog.Version::version).containsExactly("1.1");
        assertThat(catalog.termsUpcoming(SWITCH)).isEmpty();
        assertThat(catalog.privacyUpcoming(BEFORE_SWITCH)).extracting(TermsCatalog.Notice::version).containsExactly("1.2");
        assertThat(catalog.privacyUpcoming(SWITCH)).isEmpty();
    }

    @Test
    void settingsFormsAreOnlyCatalogWhenBothAreExactlyCatalog() {
        // 두 설정이 모두 catalog가 아니면 파일을 읽지 않는다(공급자 호출 없음). 기존 방식과 같다.
        TermsCatalog legacy = TermsCatalog.of("1.0|2020-01-01|reagree", "1.0", () -> {
            throw new AssertionError("legal policy must not be read in the existing form");
        });
        assertThat(legacy.isCatalog()).isFalse();
        assertThat(legacy.checkSignup(true, true, "1.0", "1.0", Instant.parse("2026-01-01T00:00:00Z"))).isEqualTo(Check.ACCEPTED);
        assertThat(legacy.checkSignup(true, true, "1.0", "1.1", Instant.parse("2026-01-01T00:00:00Z"))).isEqualTo(Check.TERMS_CHANGED);
        assertThat(legacy.current(Instant.parse("2026-01-01T00:00:00Z")).orElseThrow().version()).isEqualTo("1.0");
        assertThat(legacy.privacyCurrent(Instant.parse("1990-01-01T00:00:00Z")).orElseThrow().version()).isEqualTo("1.0");
        assertThat(TermsCatalog.of(null, " ", () -> LegalPolicyFile.parse(VALID)).isEmpty()).isTrue();

        // 하나만 catalog이면 기동을 거부한다. 둘 다 catalog인데 파일이 기대하는 형태가 아니어도 거부한다.
        assertRefused(() -> TermsCatalog.of("catalog", "1.0", () -> LegalPolicyFile.parse(VALID)), "both");
        assertRefused(() -> TermsCatalog.of("1.0|2020-01-01|reagree", "catalog", () -> LegalPolicyFile.parse(VALID)), "both");
        assertRefused(() -> TermsCatalog.of(" catalog", "catalog", () -> LegalPolicyFile.parse(VALID)), "both");
    }

    @Test
    void theFileIsRefusedWhenItsShapeIsWrong() {
        List<String> bad = List.of(
                // 알 수 없는 최상위 필드
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + "],\"extra\":1}",
                // documents 없음, 배열 아님, 객체 아님, JSON 아님
                "{}", "{\"documents\":{}}", "[]", "not json", "",
                // 문서 필드 누락 · 알 수 없는 필드
                "{\"documents\":[{\"type\":\"terms\",\"version\":\"1.0\",\"effectiveAt\":\"2026-01-01T00:00:00+09:00\",\"reagree\":true}]}",
                "{\"documents\":[{\"type\":\"terms\",\"version\":\"1.0\",\"effectiveAt\":\"2026-01-01T00:00:00+09:00\",\"reagree\":true,"
                        + "\"sha256\":\"" + H1 + "\",\"note\":\"x\"}]}",
                // 종류·버전·해시·시각·재동의 형식
                "{\"documents\":[" + doc("cookie", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + "]}",
                "{\"documents\":[" + doc("terms", "1 0", "2026-01-01T00:00:00+09:00", true, H1) + "]}",
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1.toUpperCase()) + "]}",
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, "a".repeat(63)) + "]}",
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01", true, H1) + "]}",
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00", true, H1) + "]}",
                "{\"documents\":[{\"type\":\"terms\",\"version\":\"1.0\",\"effectiveAt\":\"2026-01-01T00:00:00+09:00\","
                        + "\"reagree\":\"true\",\"sha256\":\"" + H1 + "\"}]}",
                // 처리방침은 재동의를 요구할 수 없다
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + ","
                        + doc("privacy", "1.0", "2026-01-01T00:00:00+09:00", true, H3) + "]}",
                // 같은 종류 안 버전 중복, 시행 시각 역순·동일
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + ","
                        + doc("terms", "1.0", "2026-02-01T00:00:00+09:00", false, H2) + "]}",
                "{\"documents\":[" + doc("terms", "1.0", "2026-02-01T00:00:00+09:00", true, H1) + ","
                        + doc("terms", "1.1", "2026-01-01T00:00:00+09:00", false, H2) + "]}",
                "{\"documents\":[" + doc("privacy", "1.0", "2026-02-01T00:00:00+09:00", false, H3) + ","
                        + doc("privacy", "1.1", "2026-02-01T00:00:00+09:00", false, H4) + "]}",
                // 문서 목록에 종류가 없음
                "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + "]}",
                "{\"documents\":[" + doc("privacy", "1.0", "2026-01-01T00:00:00+09:00", false, H3) + "]}",
                "{\"documents\":[]}");
        for (String json : bad) {
            assertRefused(() -> TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(json)), json);
        }
    }

    @Test
    void sameVersionInDifferentKindsIsAllowedBecauseTheyAreSeparateDocuments() {
        String json = "{\"documents\":[" + doc("terms", "1.0", "2026-01-01T00:00:00+09:00", true, H1) + ","
                + doc("privacy", "1.0", "2026-01-01T00:00:00+09:00", false, H3) + "]}";
        TermsCatalog catalog = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(json));
        assertThat(catalog.checkSignup(true, true, "1.0", "1.0", SWITCH)).isEqualTo(Check.ACCEPTED);
    }

    private static void assertRefused(ThrowingCall call, String label) {
        assertThatThrownBy(call::run).as(label).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("platform.identity.dev-ai-auth");
    }

    @FunctionalInterface
    private interface ThrowingCall {
        Object run();
    }

    private static String doc(String type, String version, String effectiveAt, boolean reagree, String sha) {
        return "{\"type\":\"" + type + "\",\"version\":\"" + version + "\",\"effectiveAt\":\"" + effectiveAt
                + "\",\"reagree\":" + reagree + ",\"sha256\":\"" + sha + "\"}";
    }
}
