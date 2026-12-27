package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.Answer;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.RevocationSource;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement.Verdict;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.VerificationReport;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ReverseResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-565 G-7 Finance 이용 자격 이관 시험. 합성 데이터만 쓴다. 회수 목록은 시험마다 주입한다.
 */
class FinanceEntitlementMigrationTest {

    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final long CREATED_MICROS = 1_700_000_300_500_000L;
    private static final long REVOKED_AT = 1_700_000_400L;
    private static final String ENT_SK = "ENT#FINANCE_HARNESS";
    private static final EmailIndexKeyer KEYER = keyer();

    private static EmailIndexKeyer keyer() {
        EmailIndexKeyProvider provider = new EmailIndexKeyProvider() {
            @Override
            public String keyId() {
                return "synthetic-key-1";
            }

            @Override
            public byte[] hmacKey() {
                byte[] key = new byte[32];
                Arrays.fill(key, (byte) 0x11);
                return key;
            }
        };
        return new HmacEmailIndexKeyer(provider);
    }

    /** 완전한 목록. ANN과 BOB이 회수됐는지는 인자로 정한다. */
    private static RevocationList list(boolean annRevoked, boolean bobRevoked) {
        java.util.HashMap<UUID, Long> revoked = new java.util.HashMap<>();
        if (annRevoked) {
            revoked.put(ANN, REVOKED_AT);
        }
        if (bobRevoked) {
            revoked.put(BOB, REVOKED_AT);
        }
        return RevocationList.complete(revoked);
    }

    private static RevocationSource source(RevocationList list) {
        return () -> list;
    }

    private static Snapshot snapshot(List<ExternalRow> externals) {
        return new Snapshot(
                List.of(new AccountRow(ANN, "ACTIVE", "ann@example.test", 1_700_000_100_123_456L, 1_700_000_100_000_000L, 0L, null),
                        new AccountRow(BOB, "ACTIVE", "bob@example.test", 1_700_000_200_000_000L, 1_700_000_200_000_000L, 0L, null)),
                List.of(new CredentialRow(ANN, "ann-login", "$2a$SYNTHETIC-HASH-ANN", 0L),
                        new CredentialRow(BOB, "bob-login", "$2a$SYNTHETIC-HASH-BOB", 0L)),
                externals);
    }

    private static Snapshot withFinance(UUID owner, String subject) {
        return snapshot(List.of(new ExternalRow(owner, IdentityFinanceEntitlement.PROVIDER, subject, CREATED_MICROS)));
    }

    private static ConversionResult convert(Snapshot source, RevocationSource revocations) {
        return new IdentityItemConverter(KEYER, revocations).convert(source);
    }

    private static List<MigratedItem> entitlements(ConversionResult result) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : result.items()) {
            if (ENT_SK.equals(item.sk())) {
                out.add(item);
            }
        }
        return out;
    }

    private static boolean hasCode(List<Issue> issues, Code code) {
        return issues.stream().anyMatch(i -> i.code() == code);
    }

    /** 자격 항목 하나를 바꾼 결과를 만든다. */
    private static ConversionResult tamper(ConversionResult result, java.util.function.UnaryOperator<MigratedItem> change) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : result.items()) {
            out.add(ENT_SK.equals(item.sk()) ? change.apply(item) : item);
        }
        return new ConversionResult(out, result.issues(), result.acceptedAccountIds());
    }

    @Test
    void 재현_회수_아님_판정이면_Finance_행이_GRANTED_자격_항목이_된다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));

        assertThat(result.issues()).isEmpty();
        assertThat(result.acceptedAccountIds()).containsExactlyInAnyOrder(ANN, BOB);
        List<MigratedItem> ent = entitlements(result);
        assertThat(ent).hasSize(1);
        MigratedItem item = ent.get(0);
        assertThat(item.table()).isEqualTo(Table.IDENTITY);
        assertThat(item.pk()).isEqualTo("ACCT#" + ANN);
        assertThat(item.attribute("state")).isEqualTo("GRANTED");
        assertThat(item.attribute("grantedAt")).isEqualTo(1_700_000_300L);
        assertThat(item.attribute("grantedAtMicros")).isEqualTo(CREATED_MICROS);
        assertThat(item.attribute("source")).isEqualTo("finance-reference");
        // 회수 아님이면 회수 시각 속성을 두지 않는다.
        assertThat(item.has("revokedAt")).isFalse();
        // 외부 로그인 항목(EXT#)은 만들지 않는다.
        assertThat(result.items()).noneMatch(i -> i.pk().startsWith("EXT#") || i.sk() != null && i.sk().startsWith("EXT#"));
        VerificationReport report = new IdentityMigrationVerifier(KEYER, source(list(false, false))).verify(source, result);
        assertThat(report.passed()).as(report.toString()).isTrue();
    }

    @Test
    void 회수됨_판정이면_REVOKED_항목에_목록의_회수_시각을_쓰고_검증도_통과한다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(true, false)));

        assertThat(result.issues()).isEmpty();
        assertThat(entitlements(result)).singleElement().satisfies(i -> {
            assertThat(i.attribute("state")).isEqualTo("REVOKED");
            assertThat(i.attribute("revokedAt")).isEqualTo(REVOKED_AT);
        });
        assertThat(new IdentityMigrationVerifier(KEYER, source(list(true, false))).verify(source, result).passed()).isTrue();
    }

    @Test
    void 시각_없는_REVOKED_답은_만들_수_없다() {
        assertThatThrownBy(() -> new Answer(Verdict.REVOKED, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Answer(Verdict.NOT_REVOKED, 5L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Answer(Verdict.UNKNOWN, 5L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 목록이_불완전하면_Finance_계정을_거부하고_GRANTED를_만들지_않는다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult withDefault = new IdentityItemConverter(KEYER).convert(source);
        ConversionResult incomplete = convert(source, () -> RevocationList.incomplete());

        for (ConversionResult result : List.of(withDefault, incomplete)) {
            assertThat(hasCode(result.issues(), Code.FINANCE_REVOCATION_UNKNOWN)).isTrue();
            assertThat(result.acceptedAccountIds()).doesNotContain(ANN).contains(BOB);
            assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
            assertThat(result.items()).noneMatch(i -> "GRANTED".equals(i.attribute("state")));
        }
    }

    @Test
    void 불완전한_목록에_계정이_있어도_답은_모름이다() {
        // 목록 표식이 불완전이면 항목이 있어도 답은 모름이다. 부분 목록으로 GRANTED를 얻을 수 없다.
        Answer answer = IdentityFinanceEntitlement.once(() -> RevocationList.incomplete()).read().answerFor(ANN);
        assertThat(answer.verdict()).isEqualTo(Verdict.UNKNOWN);
    }

    @Test
    void provider_subject가_계정_번호와_다르면_계정을_격리하고_쓰지_않는다() {
        Snapshot source = withFinance(ANN, "not-the-account-id");
        ConversionResult result = convert(source, source(list(false, false)));

        assertThat(hasCode(result.issues(), Code.FINANCE_SUBJECT_MISMATCH)).isTrue();
        assertThat(result.acceptedAccountIds()).doesNotContain(ANN);
        assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
    }

    @Test
    void 한_계정에_Finance_행이_둘_이상이면_계정을_격리한다() {
        Snapshot source = snapshot(List.of(
                new ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), CREATED_MICROS),
                new ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), CREATED_MICROS + 1)));
        ConversionResult result = convert(source, source(list(false, false)));

        assertThat(hasCode(result.issues(), Code.FINANCE_DUPLICATE)).isTrue();
        assertThat(result.acceptedAccountIds()).doesNotContain(ANN);
        assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
    }

    @Test
    void 알_수_없는_다른_provider는_지금처럼_UNKNOWN_ENUM으로_거부한다() {
        Snapshot source = snapshot(List.of(new ExternalRow(ANN, "other-idp", "subject-1", CREATED_MICROS)));
        ConversionResult result = convert(source, source(list(false, false)));

        // 기존 규칙: 외부 행 이슈는 그 행만 건너뛰고 이슈를 남긴다. 이슈가 있으면 실행은 거부(REJECTED)로 끝난다.
        assertThat(hasCode(result.issues(), Code.UNKNOWN_ENUM)).isTrue();
        assertThat(result.items()).noneMatch(i -> i.pk().startsWith("EXT#other-idp") || ENT_SK.equals(i.sk()));
    }

    @Test
    void 검증기는_판정과_다른_자격_상태를_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));
        ConversionResult tampered = tamper(result, i -> i.with("state", "REVOKED").with("revokedAt", REVOKED_AT));
        VerificationReport report = new IdentityMigrationVerifier(KEYER, source(list(false, false))).verify(source, tampered);

        assertThat(report.passed()).isFalse();
        assertThat(report.has(Code.ATTRIBUTE_MISMATCH)).isTrue();
    }

    @Test
    void 검증기는_회수된_자격에_회수_시각이_없으면_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(true, false)));
        ConversionResult noRevokedAt = tamper(result, i -> i.without("revokedAt"));
        VerificationReport report = new IdentityMigrationVerifier(KEYER, source(list(true, false))).verify(source, noRevokedAt);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations()).anySatisfy(v -> assertThat(v.attribute()).isEqualTo("revokedAt"));
    }

    @Test
    void 검증기는_회수되지_않은_자격에_회수_시각이_있으면_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));
        ConversionResult withRevokedAt = tamper(result, i -> i.with("revokedAt", REVOKED_AT));
        VerificationReport report = new IdentityMigrationVerifier(KEYER, source(list(false, false))).verify(source, withRevokedAt);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations()).anySatisfy(v -> assertThat(v.attribute()).isEqualTo("revokedAt"));
    }

    @Test
    void 검증기는_모름_판정으로_수락된_Finance_계정을_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));
        VerificationReport report = new IdentityMigrationVerifier(KEYER).verify(source, result);

        assertThat(report.passed()).isFalse();
        assertThat(report.has(Code.FINANCE_REVOCATION_UNKNOWN)).isTrue();
    }

    @Test
    void 역변환은_GRANTED_자격을_Finance_외부_행으로_되돌리고_원천과_같다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));
        ReverseResult reversed = new IdentityReverseItemConverter().reverse(result.items());

        assertThat(reversed.passed()).as(reversed.issues().toString()).isTrue();
        assertThat(reversed.snapshot().externals()).containsExactly(source.externals().get(0));
        assertThat(reversed.revokedFinance()).isEmpty();
    }

    @Test
    void 역변환은_REVOKED_자격을_외부_행으로_만들지_않고_회수_계정으로_따로_보고한다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(true, false)));
        ReverseResult reversed = new IdentityReverseItemConverter().reverse(result.items());

        // 계정과 나머지 연결은 되돌아오고, 자격 행만 만들지 않는다.
        assertThat(reversed.passed()).as(reversed.issues().toString()).isTrue();
        assertThat(reversed.revokedFinance()).containsExactly(ANN);
        assertThat(reversed.snapshot().externals()).noneMatch(e -> e.provider().equals(IdentityFinanceEntitlement.PROVIDER));
        assertThat(reversed.snapshot().accounts()).anyMatch(a -> a.id().equals(ANN));
    }

    @Test
    void 역변환은_형식이_틀린_자격_항목이면_실패하고_계정을_제외한다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult granted = convert(source, source(list(false, false)));
        ConversionResult revoked = convert(source, source(list(true, false)));

        // GRANTED인데 회수 시각이 있다.
        ReverseResult grantedWithRevokedAt = new IdentityReverseItemConverter().reverse(
                tamper(granted, i -> i.with("revokedAt", REVOKED_AT)).items());
        assertThat(grantedWithRevokedAt.passed()).isFalse();
        assertThat(hasCode(grantedWithRevokedAt.issues(), Code.INVALID_VALUE)).isTrue();
        assertThat(grantedWithRevokedAt.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));

        // REVOKED인데 회수 시각이 없다.
        ReverseResult revokedNoTime = new IdentityReverseItemConverter().reverse(
                tamper(revoked, i -> i.without("revokedAt")).items());
        assertThat(revokedNoTime.passed()).isFalse();
        assertThat(hasCode(revokedNoTime.issues(), Code.MISSING_VALUE)).isTrue();

        // 알 수 없는 state 값.
        ReverseResult unknownState = new IdentityReverseItemConverter().reverse(
                tamper(granted, i -> i.with("state", "PAUSED")).items());
        assertThat(unknownState.passed()).isFalse();
        assertThat(hasCode(unknownState.issues(), Code.UNKNOWN_ENUM)).isTrue();
    }

    @Test
    void 자격_항목_수는_계정_묶음에_한_개씩_더해진다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, source(list(false, false)));
        // 계정 2개: 각 4 + 상태 1. Finance 자격 1개. 외부 로그인 정방향·역참조는 없다.
        assertThat(result.items()).hasSize(4 * 2 + 2 + 1);
    }

    @Test
    void 회수_목록에만_있고_원천에_Finance_행이_없는_계정은_항목을_만들지_않는다() {
        RevocationList revokedList = list(true, true);
        Set<UUID> sourceFinance = Set.of(ANN);
        // BOB은 목록에만 있다. 항목을 만들지 않고 건수로만 센다.
        assertThat(revokedList.countNotInSource(sourceFinance).getAsInt()).isEqualTo(1);
        ConversionResult result = convert(snapshot(List.of(
                new ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), CREATED_MICROS))), source(revokedList));
        assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + BOB) && ENT_SK.equals(i.sk()));
        // 불완전한 목록은 셀 수 없다.
        assertThat(RevocationList.incomplete().countNotInSource(sourceFinance).isPresent()).isFalse();
    }

    @Test
    void 판정_입력은_목록을_한_번만_읽는다() {
        int[] reads = {0};
        RevocationSource counting = () -> {
            reads[0]++;
            return list(false, false);
        };
        RevocationSource once = IdentityFinanceEntitlement.once(counting);
        once.read();
        once.read();
        assertThat(reads[0]).isEqualTo(1);
    }
}
