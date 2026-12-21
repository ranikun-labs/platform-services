package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.VerificationReport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-565 V-02 합성 데이터 시험. 실제 DB·AWS를 쓰지 않는다. 모든 이메일·해시·키 값은 가짜다.
 */
class IdentityMigrationVerifierTest {

    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final String ANN_EMAIL = "ann@example.test";
    private static final String BOB_EMAIL = "bob@example.test";
    private static final String ANN_HASH = "$2a$SYNTHETIC-HASH-ANN";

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
                java.util.Arrays.fill(key, (byte) 0x11);
                return key;
            }
        };
        return new HmacEmailIndexKeyer(provider);
    }

    private static Snapshot sample() {
        List<AccountRow> accounts = List.of(
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, 1_700_000_000_123_456L, 1_700_000_100_000_000L, 0L, null),
                new AccountRow(BOB, "INACTIVE", "  Bob@Example.TEST ", 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "GRANTED"));
        List<CredentialRow> credentials = List.of(
                new CredentialRow(ANN, "ann-login", ANN_HASH, 0L),
                new CredentialRow(BOB, "bob-login", "$2a$SYNTHETIC-HASH-BOB", 2L));
        List<ExternalRow> externals = List.of(
                new ExternalRow(ANN, "google", "synthetic-sub-1", 1_700_000_300_500_000L));
        return new Snapshot(accounts, credentials, externals);
    }

    private static ConversionResult convert(Snapshot snapshot) {
        return new IdentityItemConverter(KEYER).convert(snapshot);
    }

    private static VerificationReport verify(Snapshot snapshot, ConversionResult result) {
        return new IdentityMigrationVerifier(KEYER).verify(snapshot, result);
    }

    private static VerificationReport verifyWith(Snapshot snapshot, List<MigratedItem> items) {
        ConversionResult base = convert(snapshot);
        return verify(snapshot, new ConversionResult(items, base.issues(), base.acceptedAccountIds()));
    }

    private static List<MigratedItem> mutate(List<MigratedItem> items, Predicate<MigratedItem> target,
                                             UnaryOperator<MigratedItem> change) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : items) {
            out.add(target.test(item) ? change.apply(item) : item);
        }
        return out;
    }

    private static Predicate<MigratedItem> profileOf(UUID id) {
        return i -> i.table() == Table.IDENTITY && ("ACCT#" + id).equals(i.pk()) && "PROFILE".equals(i.sk());
    }

    private static Predicate<MigratedItem> emailLock() {
        return i -> i.table() == Table.IDENTITY && i.pk().startsWith("EMAIL#") && "OWNER".equals(i.sk());
    }

    @Test
    void 정상_합성_데이터는_변환과_검증을_모두_통과한다() {
        Snapshot snapshot = sample();
        ConversionResult result = convert(snapshot);

        assertThat(result.issues()).isEmpty();
        assertThat(result.acceptedAccountIds()).containsExactlyInAnyOrder(ANN, BOB);
        // 계정당 PROFILE·EMAIL·LOGIN·CRED 4개 + 외부 계정 2개(정방향·역참조) + 상태 항목 1개씩
        assertThat(result.items()).hasSize(4 * 2 + 2 + 2);

        VerificationReport report = verify(snapshot, result);
        assertThat(report.passed()).as(report.toString()).isTrue();
    }

    @Test
    void 대소문자와_공백만_다른_중복_이메일은_같은_잠금_키로_검출한다() {
        Snapshot base = sample();
        AccountRow bob = new AccountRow(BOB, "ACTIVE", "ANN@example.test", 1L, 1L, 0L, null);
        Snapshot dup = new Snapshot(List.of(base.accounts().get(0), bob), base.credentials(), List.of());
        VerificationReport report = verify(dup, convert(dup));

        assertThat(report.has(Code.DUPLICATE_KEY)).isTrue();
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.DUPLICATE_KEY);
            assertThat(v.attribute()).isEqualTo("EMAIL#");
            assertThat(v.accountIds()).containsExactly(ANN.toString(), BOB.toString());
        });
    }

    @Test
    void NFC와_NFD만_다른_중복_이메일도_같은_키로_검출한다() {
        String nfc = "caf\u00e9@example.test";
        String nfd = "cafe\u0301@example.test";
        AccountRow a = new AccountRow(ANN, "ACTIVE", nfc, 1L, 1L, 0L, null);
        AccountRow b = new AccountRow(BOB, "ACTIVE", nfd, 1L, 1L, 0L, null);
        Snapshot snapshot = new Snapshot(List.of(a, b), List.of(
                new CredentialRow(ANN, "ann-login", ANN_HASH, 0L),
                new CredentialRow(BOB, "bob-login", "$2a$SYNTHETIC-HASH-BOB", 0L)), List.of());

        assertThat(verify(snapshot, convert(snapshot)).has(Code.DUPLICATE_KEY)).isTrue();
    }

    @Test
    void 같은_로그인_ID는_중복으로_검출한다() {
        Snapshot base = sample();
        Snapshot dup = new Snapshot(base.accounts(), List.of(
                new CredentialRow(ANN, "same-login", ANN_HASH, 0L),
                new CredentialRow(BOB, "same-login", "$2a$SYNTHETIC-HASH-BOB", 0L)), List.of());

        assertThat(verify(dup, convert(dup)).violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.DUPLICATE_KEY);
            assertThat(v.attribute()).isEqualTo("LOGIN#");
        });
    }

    @Test
    void 계정이_없는_외부_계정은_고아로_거부하고_항목을_만들지_않는다() {
        Snapshot base = sample();
        UUID missing = UUID.fromString("33333333-3333-4333-8333-333333333333");
        Snapshot orphan = new Snapshot(base.accounts(), base.credentials(),
                List.of(new ExternalRow(missing, "google", "synthetic-sub-orphan", 1L)));
        ConversionResult result = convert(orphan);

        assertThat(result.issues()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo(Code.ORPHAN_REFERENCE);
            assertThat(i.accountIds()).containsExactly(missing.toString());
        });
        assertThat(verify(orphan, result).has(Code.ORPHAN_REFERENCE)).isTrue();
        assertThat(result.items()).noneMatch(i -> i.pk().contains("synthetic-sub-orphan"));
    }

    @Test
    void 외부_계정_역참조가_다른_계정을_가리키면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(),
                i -> i.table() == Table.IDENTITY && i.pk().equals("ACCT#" + ANN) && i.sk().startsWith("EXT#"),
                i -> i.with("accountId", BOB.toString()));

        assertThat(verifyWith(snapshot, items).has(Code.EXT_BACKREF_MISMATCH)).isTrue();
    }

    @Test
    void 런타임_형태의_역참조_항목은_accountId_없이도_통과한다() {
        // DynamoGoogleAccountAdapter가 쓰는 역참조는 linkedAt만 가진다. 키(ACCT#<id>/EXT#...)로 계정을 식별한다.
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(),
                i -> i.table() == Table.IDENTITY && i.pk().equals("ACCT#" + ANN) && i.sk().startsWith("EXT#"),
                i -> i.without("accountId"));

        VerificationReport report = verifyWith(snapshot, items);
        assertThat(report.passed()).as(report.toString()).isTrue();
    }

    @Test
    void 마이크로초_시각을_그대로_쓰면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(ANN),
                i -> i.with("createdAt", 1_700_000_000_123_456L));

        VerificationReport report = verifyWith(snapshot, items);
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.TIME_MISMATCH);
            assertThat(v.attribute()).isEqualTo("createdAt");
        });
    }

    @Test
    void 마이크로초_보조_속성이_없으면_검출한다() {
        // RPL-565: 정방향은 createdAtMicros를 함께 쓴다. 빠지면 정밀도 손실이 조용히 통과하므로 검출한다.
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(ANN),
                i -> i.without("createdAtMicros"));

        VerificationReport report = verifyWith(snapshot, items);
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.MISSING_VALUE);
            assertThat(v.attribute()).isEqualTo("createdAtMicros");
        });
    }

    @Test
    void 마이크로초_보조_속성이_원천과_다르면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(BOB),
                i -> i.with("createdAtMicros", 1_700_000_200_000_000L));

        assertThat(verifyWith(snapshot, items).has(Code.TIME_MISMATCH)).isTrue();
    }

    @Test
    void 반올림한_시각은_초_내림과_달라_검출한다() {
        // BOB의 createdAt은 1_700_000_200.999999초다. floor는 ...200, round는 ...201이다.
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(BOB),
                i -> i.with("createdAt", 1_700_000_201L));

        assertThat(verifyWith(snapshot, items).has(Code.TIME_MISMATCH)).isTrue();
    }

    @Test
    void 시각이_문자열이면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(ANN),
                i -> i.with("createdAt", "2023-11-14T22:13:20Z"));

        assertThat(verifyWith(snapshot, items).has(Code.TIME_MISMATCH)).isTrue();
    }

    @Test
    void 이메일_잠금에_legacyUnverified_표식이_없으면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), emailLock(),
                i -> i.without("legacyUnverified"));

        assertThat(verifyWith(snapshot, items).has(Code.LOCK_MARKER_MISSING)).isTrue();
    }

    @Test
    void 미인증_잠금에_verifiedAt이나_pendingExpiresAt이_있으면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), emailLock(),
                i -> i.with("verifiedAt", 1_700_000_000L));

        assertThat(verifyWith(snapshot, items).has(Code.LOCK_HAS_VERIFIED_OR_PENDING)).isTrue();
    }

    @Test
    void 이메일_잠금_키가_런타임_HMAC_키와_다르면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), emailLock(),
                i -> new MigratedItem(i.table(), "EMAIL#synthetic-key-1#0000", i.sk(), i.attributes()));

        assertThat(verifyWith(snapshot, items).has(Code.EMAIL_KEY_MISMATCH)).isTrue();
    }

    @Test
    void 평문_이메일_키_구현은_검증기에서_거부한다() {
        assertThatThrownBy(() -> new IdentityMigrationVerifier(EmailIndexKeyer.PLAINTEXT_LEGACY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IdentityItemConverter(EmailIndexKeyer.PLAINTEXT_LEGACY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 미매핑_상태_WITHDRAWN은_추정_매핑하지_않고_계정을_거부한다() {
        Snapshot base = sample();
        AccountRow withdrawn = new AccountRow(BOB, "WITHDRAWN", BOB_EMAIL, 1L, 1L, 0L, null);
        Snapshot snapshot = new Snapshot(List.of(base.accounts().get(0), withdrawn), base.credentials(), List.of());
        ConversionResult result = convert(snapshot);

        assertThat(result.issues()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo(Code.UNKNOWN_ENUM);
            assertThat(i.accountIds()).containsExactly(BOB.toString());
        });
        assertThat(result.acceptedAccountIds()).doesNotContain(BOB);
        assertThat(result.items()).noneMatch(i -> BOB.toString().equals(i.pk()) || i.pk().equals("ACCT#" + BOB));
    }

    @Test
    void 이메일이_NULL이면_거부하고_형식이_틀리면_별도로_거부한다() {
        Snapshot base = sample();
        Snapshot nullEmail = new Snapshot(
                List.of(new AccountRow(ANN, "ACTIVE", null, 1L, 1L, 0L, null)), base.credentials(), List.of());
        assertThat(convert(nullEmail).issues()).anySatisfy(i -> assertThat(i.code()).isEqualTo(Code.MISSING_VALUE));

        Snapshot badEmail = new Snapshot(
                List.of(new AccountRow(ANN, "ACTIVE", "no-at-sign", 1L, 1L, 0L, null)), base.credentials(), List.of());
        assertThat(convert(badEmail).issues()).anySatisfy(i -> assertThat(i.code()).isEqualTo(Code.INVALID_EMAIL));
    }

    @Test
    void 자격_증명이_없는_계정은_거부한다() {
        Snapshot base = sample();
        Snapshot noCred = new Snapshot(base.accounts(), List.of(base.credentials().get(1)), List.of());
        ConversionResult result = convert(noCred);

        assertThat(result.issues()).anySatisfy(i -> {
            assertThat(i.code()).isEqualTo(Code.MISSING_VALUE);
            assertThat(i.accountIds()).containsExactly(ANN.toString());
        });
        assertThat(result.acceptedAccountIds()).containsExactly(BOB);
    }

    @Test
    void 프로필의_이메일이_정규화되지_않은_원문이면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(), profileOf(BOB),
                i -> i.with("primaryEmail", "  Bob@Example.TEST "));

        assertThat(verifyWith(snapshot, items).violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.ATTRIBUTE_MISMATCH);
            assertThat(v.attribute()).isEqualTo("primaryEmail");
        });
    }

    @Test
    void 항목_수가_원천과_다르면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = new ArrayList<>(convert(snapshot).items());
        items.add(new MigratedItem(Table.IDENTITY, "ACCT#" + ANN, "UNEXPECTED", java.util.Map.of("accountId", ANN.toString())));

        assertThat(verifyWith(snapshot, items).has(Code.COUNT_MISMATCH)).isTrue();
    }

    @Test
    void 항목이_빠지면_누락으로_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = new ArrayList<>(convert(snapshot).items());
        items.removeIf(i -> i.table() == Table.ACCOUNT_STATUS && ANN.toString().equals(i.pk()));

        VerificationReport report = verifyWith(snapshot, items);
        assertThat(report.has(Code.MISSING_ITEM)).isTrue();
        assertThat(report.has(Code.COUNT_MISMATCH)).isTrue();
    }

    @Test
    void 상태_버전이나_devAiAccess가_원천과_다르면_검출한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(convert(snapshot).items(),
                i -> i.table() == Table.ACCOUNT_STATUS && BOB.toString().equals(i.pk()),
                i -> i.with("version", 9L).without("devAiAccess"));

        VerificationReport report = verifyWith(snapshot, items);
        assertThat(report.violations()).anySatisfy(v -> assertThat(v.attribute()).isEqualTo("version"));
        assertThat(report.violations()).anySatisfy(v -> assertThat(v.attribute()).isEqualTo("devAiAccess"));
    }

    @Test
    void 보고와_이슈와_항목_문자열에는_평문_이메일과_해시가_없다() {
        Snapshot snapshot = sample();
        AccountRow dup = new AccountRow(BOB, "ACTIVE", "ann@example.test", 1L, 1L, 0L, null);
        Snapshot bad = new Snapshot(List.of(snapshot.accounts().get(0), dup), snapshot.credentials(), snapshot.externals());
        ConversionResult result = convert(bad);
        VerificationReport report = verify(bad, result);

        String rendered = report.toString() + result.issues() + result.items()
                + snapshot.accounts() + snapshot.credentials() + snapshot.externals();
        assertThat(rendered).doesNotContain(ANN_EMAIL).doesNotContain(ANN_HASH).doesNotContain("synthetic-sub-1");
        assertThat(rendered).doesNotContain("Bob@Example").doesNotContain("SYNTHETIC-HASH-BOB");
    }

    @Test
    void 결과가_비어_있으면_모든_원천_계정이_빠졌다고_실패한다() {
        // 수정 전에는 수락 집합만 봐서 빈 결과가 PASS였다(거짓 성공).
        Snapshot snapshot = sample();
        VerificationReport report = verify(snapshot, new ConversionResult(List.of(), List.of(), Set.of()));

        assertThat(report.passed()).isFalse();
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.MISSING_ITEM);
            assertThat(v.accountIds()).containsExactly(ANN.toString());
        });
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.MISSING_ITEM);
            assertThat(v.accountIds()).containsExactly(BOB.toString());
        });
    }

    @Test
    void 일부_계정이_결과에서_빠지면_누락으로_실패한다() {
        // BOB을 수락 집합과 항목 모두에서 뺀 결과. 수정 전에는 BOB이 조용히 건너뛰어져 PASS였다.
        Snapshot snapshot = sample();
        Snapshot annOnly = new Snapshot(List.of(snapshot.accounts().get(0)), List.of(snapshot.credentials().get(0)),
                List.of(snapshot.externals().get(0)));
        VerificationReport report = verify(snapshot, convert(annOnly));

        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.MISSING_ITEM);
            assertThat(v.accountIds()).containsExactly(BOB.toString());
        });
    }

    @Test
    void 원천에_없는_계정을_수락하면_고아로_실패한다() {
        Snapshot snapshot = sample();
        UUID ghost = UUID.fromString("44444444-4444-4444-8444-444444444444");
        VerificationReport report = verify(snapshot, new ConversionResult(List.of(), List.of(), Set.of(ghost)));

        assertThat(report.has(Code.ORPHAN_REFERENCE)).isTrue();
    }

    @Test
    void 수락된_WITHDRAWN_계정은_결과가_수락해도_검증기가_거부한다() {
        // 원천 상태는 WITHDRAWN이고 결과는 이를 ACTIVE 계열처럼 수락·기록한 위조 결과다. 수정 전에는 PASS였다.
        Snapshot base = sample();
        Snapshot withdrawnSource = new Snapshot(
                List.of(base.accounts().get(0), new AccountRow(BOB, "WITHDRAWN", BOB_EMAIL, 1L, 1L, 0L, null)),
                base.credentials(), List.of(base.externals().get(0)));
        List<MigratedItem> forged = mutate(convert(sample()).items(),
                i -> i.table() == Table.ACCOUNT_STATUS && BOB.toString().equals(i.pk()),
                i -> i.with("accountStatus", "WITHDRAWN"));
        VerificationReport report = verify(withdrawnSource,
                new ConversionResult(forged, List.of(), Set.of(ANN, BOB)));

        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.UNKNOWN_ENUM);
            assertThat(v.attribute()).isEqualTo("status");
        });
    }

    @Test
    void 수락된_계정의_외부_계정_provider가_google이_아니면_실패한다() {
        Snapshot base = sample();
        Snapshot githubSource = new Snapshot(base.accounts(), base.credentials(),
                List.of(new ExternalRow(ANN, "github", "synthetic-sub-1", 1_700_000_300_500_000L)));
        VerificationReport report = verify(githubSource, convert(sample()));

        assertThat(report.has(Code.UNKNOWN_ENUM)).isTrue();
    }

    @Test
    void 중복_키_보고에_키_원문이_없다() {
        // accountId 없는 중복 항목의 pk에 외부 subject가 들어 있다. 수정 전에는 pk 원문이 보고에 들어갔다.
        List<MigratedItem> items = new ArrayList<>(convert(sample()).items());
        MigratedItem secret = new MigratedItem(Table.IDENTITY, "EXT#google#secret-sub-xyz", "OWNER",
                java.util.Map.of("createdAt", 1L));
        items.add(secret);
        items.add(secret);
        VerificationReport report = verifyWith(sample(), items);

        assertThat(report.has(Code.DUPLICATE_KEY)).isTrue();
        assertThat(report.violations()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.DUPLICATE_KEY);
            assertThat(v.accountIds()).containsExactly("EXT#");
        });
        assertThat(report.toString()).doesNotContain("secret-sub-xyz");
    }

    @Test
    void 런타임_HMAC_형식이_아닌_이메일_키_함수는_검증기와_변환기에서_거부한다() {
        // 참조 동일성만 보던 시절에는 항등 람다가 통과했다. 샘플 출력 형식으로 거부해야 한다.
        EmailIndexKeyer identity = s -> s;
        EmailIndexKeyer constant = s -> "synthetic-key-1#not-hex";

        assertThatThrownBy(() -> new IdentityMigrationVerifier(identity))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IdentityItemConverter(identity))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IdentityMigrationVerifier(constant))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
