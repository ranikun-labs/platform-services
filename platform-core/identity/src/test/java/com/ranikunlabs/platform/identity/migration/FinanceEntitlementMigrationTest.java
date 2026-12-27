package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-565 G-7 Finance 이용 자격 이관 시험. 합성 데이터만 쓴다. 판정은 시험마다 주입한 {@link RevocationSource}다.
 */
class FinanceEntitlementMigrationTest {

    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final long CREATED_MICROS = 1_700_000_300_500_000L;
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

    private static RevocationSource all(Verdict verdict) {
        return id -> verdict;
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

    private static ConversionResult convert(Snapshot source, Verdict verdict) {
        return new IdentityItemConverter(KEYER, all(verdict)).convert(source);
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

    @Test
    void 재현_회수_아님_판정이면_Finance_행이_GRANTED_자격_항목이_된다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);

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
        // 외부 로그인 항목(EXT#)은 만들지 않는다.
        assertThat(result.items()).noneMatch(i -> i.pk().startsWith("EXT#") || i.sk() != null && i.sk().startsWith("EXT#"));
        VerificationReport report = new IdentityMigrationVerifier(KEYER, all(Verdict.NOT_REVOKED)).verify(source, result);
        assertThat(report.passed()).as(report.toString()).isTrue();
    }

    @Test
    void 회수됨_판정이면_REVOKED_항목으로_쓰고_검증도_통과한다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.REVOKED);

        assertThat(result.issues()).isEmpty();
        assertThat(entitlements(result)).singleElement().satisfies(i -> assertThat(i.attribute("state")).isEqualTo("REVOKED"));
        assertThat(new IdentityMigrationVerifier(KEYER, all(Verdict.REVOKED)).verify(source, result).passed()).isTrue();
    }

    @Test
    void 회수_판정이_모름이면_그_계정을_거부하고_GRANTED_항목을_만들지_않는다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult withDefault = new IdentityItemConverter(KEYER).convert(source);
        ConversionResult unknown = convert(source, Verdict.UNKNOWN);

        for (ConversionResult result : List.of(withDefault, unknown)) {
            assertThat(hasCode(result.issues(), Code.FINANCE_REVOCATION_UNKNOWN)).isTrue();
            assertThat(result.acceptedAccountIds()).doesNotContain(ANN).contains(BOB);
            assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
            assertThat(result.items()).noneMatch(i -> "GRANTED".equals(i.attribute("state")));
        }
    }

    @Test
    void provider_subject가_계정_번호와_다르면_계정을_격리하고_쓰지_않는다() {
        Snapshot source = withFinance(ANN, "not-the-account-id");
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);

        assertThat(hasCode(result.issues(), Code.FINANCE_SUBJECT_MISMATCH)).isTrue();
        assertThat(result.acceptedAccountIds()).doesNotContain(ANN);
        assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
    }

    @Test
    void 한_계정에_Finance_행이_둘_이상이면_계정을_격리한다() {
        Snapshot source = snapshot(List.of(
                new ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), CREATED_MICROS),
                new ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), CREATED_MICROS + 1)));
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);

        assertThat(hasCode(result.issues(), Code.FINANCE_DUPLICATE)).isTrue();
        assertThat(result.acceptedAccountIds()).doesNotContain(ANN);
        assertThat(result.items()).noneMatch(i -> i.pk().equals("ACCT#" + ANN));
    }

    @Test
    void 알_수_없는_다른_provider는_지금처럼_UNKNOWN_ENUM으로_거부한다() {
        Snapshot source = snapshot(List.of(new ExternalRow(ANN, "other-idp", "subject-1", CREATED_MICROS)));
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);

        // 기존 규칙: 외부 행 이슈는 그 행만 건너뛰고 이슈를 남긴다. 이슈가 있으면 실행은 거부(REJECTED)로 끝난다.
        assertThat(hasCode(result.issues(), Code.UNKNOWN_ENUM)).isTrue();
        assertThat(result.items()).noneMatch(i -> i.pk().startsWith("EXT#other-idp") || entitlementOf(i));
    }

    private static boolean entitlementOf(MigratedItem item) {
        return ENT_SK.equals(item.sk());
    }

    @Test
    void 검증기는_판정과_다른_자격_상태를_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);
        List<MigratedItem> tampered = new ArrayList<>();
        for (MigratedItem item : result.items()) {
            tampered.add(ENT_SK.equals(item.sk()) ? item.with("state", "REVOKED") : item);
        }
        VerificationReport report = new IdentityMigrationVerifier(KEYER, all(Verdict.NOT_REVOKED))
                .verify(source, new ConversionResult(tampered, result.issues(), result.acceptedAccountIds()));

        assertThat(report.passed()).isFalse();
        assertThat(report.has(Code.ATTRIBUTE_MISMATCH)).isTrue();
    }

    @Test
    void 검증기는_모름_판정으로_수락된_Finance_계정을_실패로_본다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);
        VerificationReport report = new IdentityMigrationVerifier(KEYER).verify(source, result);

        assertThat(report.passed()).isFalse();
        assertThat(report.has(Code.FINANCE_REVOCATION_UNKNOWN)).isTrue();
    }

    @Test
    void 역변환은_GRANTED_자격을_Finance_외부_행으로_되돌리고_원천과_같다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);
        ReverseResult reversed = new IdentityReverseItemConverter().reverse(result.items());

        assertThat(reversed.passed()).as(reversed.issues().toString()).isTrue();
        assertThat(reversed.snapshot().externals()).containsExactly(source.externals().get(0));
    }

    @Test
    void 역변환은_REVOKED_자격을_되살리지_않고_그_계정을_제외한다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.REVOKED);
        ReverseResult reversed = new IdentityReverseItemConverter().reverse(result.items());

        assertThat(reversed.passed()).isFalse();
        assertThat(hasCode(reversed.issues(), Code.FINANCE_REVOKED_NOT_RESTORED)).isTrue();
        assertThat(reversed.snapshot().externals()).noneMatch(e -> e.provider().equals(IdentityFinanceEntitlement.PROVIDER));
        assertThat(reversed.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));
    }

    @Test
    void 자격_항목_수는_계정_묶음에_한_개씩_더해진다() {
        Snapshot source = withFinance(ANN, ANN.toString());
        ConversionResult result = convert(source, Verdict.NOT_REVOKED);
        // 계정 2개: 각 4 + 상태 1. Finance 자격 1개. 외부 로그인 정방향·역참조는 없다.
        assertThat(result.items()).hasSize(4 * 2 + 2 + 1);
    }
}
