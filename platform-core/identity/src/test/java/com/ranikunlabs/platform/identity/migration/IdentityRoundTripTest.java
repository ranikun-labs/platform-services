package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.Revocation;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ReverseResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-565 역방향 변환(DynamoDB 항목 → PostgreSQL 모양) 왕복 시험. 합성 데이터만 쓴다. 실제 DB·AWS를 쓰지 않는다.
 *
 * <p>RPL-565: 정방향은 시각의 마이크로초를 보조 속성({@code <속성>Micros})으로 함께 쓰므로, 왕복 기준(canonical)은
 * 시각을 원천 마이크로초 그대로 둔다. 허용 차이는 이메일 정규화 하나뿐이다(설계 §7.2 "정규화 승인 전까지 손실 불허").
 * 구 형식(초만 있는 항목)은 별도 시험에서 초 × 10^6으로 읽히는 것을 고정한다.
 */
class IdentityRoundTripTest {

    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID GHOST = UUID.fromString("44444444-4444-4444-8444-444444444444");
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
                Arrays.fill(key, (byte) 0x11);
                return key;
            }
        };
        return new HmacEmailIndexKeyer(provider);
    }

    private static Snapshot sample() {
        List<AccountRow> accounts = List.of(
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, 1_700_000_000_123_456L, 1_700_000_100_000_000L, 0L, null),
                new AccountRow(BOB, "INACTIVE", "  Bob@Example.TEST ", 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L,
                        "GRANTED"));
        List<CredentialRow> credentials = List.of(
                new CredentialRow(ANN, "ann-login", ANN_HASH, 0L),
                new CredentialRow(BOB, "bob-login", "$2a$SYNTHETIC-HASH-BOB", 2L));
        List<ExternalRow> externals = List.of(
                new ExternalRow(ANN, "google", "synthetic-sub-1", 1_700_000_300_500_000L));
        return new Snapshot(accounts, credentials, externals);
    }

    private static ConversionResult forward(Snapshot snapshot) {
        return new IdentityItemConverter(KEYER).convert(snapshot);
    }

    private static ReverseResult reverse(List<MigratedItem> items) {
        return reverse(items, new IdentityReverseItemConverter.ExistingRows.ConfirmedEmpty(), confirmed());
    }

    private static ReverseResult reverse(List<MigratedItem> items, IdentityReverseItemConverter.ExistingRows existing,
                                         RevocationList list) {
        return new IdentityReverseItemConverter().reverse(items,
                new IdentityReverseItemConverter.Target(IdentityReverseItemConverter.LATEST_SCHEMA_VERSION,
                        IdentityReverseItemConverter.RevocationMarkers.EXISTING_TABLE_PRESERVED,
                        existing), list);
    }

    /** 왕복 기준. 시각은 원천 마이크로초 그대로, 이메일은 정규화만 적용한다. 그 밖의 값은 원천 그대로다. */
    private static Snapshot canonical(Snapshot source, Set<UUID> accepted) {
        List<AccountRow> accounts = source.accounts().stream()
                .filter(a -> accepted.contains(a.id()))
                .map(a -> new AccountRow(a.id(), a.status(), DevAiEmail.normalize(a.primaryEmail()).orElseThrow(),
                        a.createdAtMicros(), a.updatedAtMicros(), a.version(), a.devAiAccess()))
                .sorted((x, y) -> x.id().toString().compareTo(y.id().toString()))
                .toList();
        List<CredentialRow> credentials = source.credentials().stream()
                .filter(c -> accepted.contains(c.accountId()))
                .sorted((x, y) -> x.accountId().toString().compareTo(y.accountId().toString()))
                .toList();
        List<ExternalRow> externals = source.externals().stream()
                .filter(e -> accepted.contains(e.accountId()) && "google".equals(e.provider())
                        && e.providerSubject() != null && !e.providerSubject().isBlank())
                .map(e -> new ExternalRow(e.accountId(), e.provider(), e.providerSubject(), e.createdAtMicros()))
                .sorted((x, y) -> x.accountId().toString().compareTo(y.accountId().toString()))
                .toList();
        return new Snapshot(accounts, credentials, externals);
    }

    private static List<MigratedItem> mutate(List<MigratedItem> items, Predicate<MigratedItem> target,
                                             UnaryOperator<MigratedItem> change) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : items) {
            out.add(target.test(item) ? change.apply(item) : item);
        }
        return out;
    }

    private static List<MigratedItem> dropped(List<MigratedItem> items, Predicate<MigratedItem> target) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : items) {
            if (!target.test(item)) {
                out.add(item);
            }
        }
        return out;
    }

    private static Predicate<MigratedItem> profileOf(UUID id) {
        return i -> i.table() == Table.IDENTITY && ("ACCT#" + id).equals(i.pk()) && "PROFILE".equals(i.sk());
    }

    private static MigratedItem finance(UUID id, Map<String, Object> attributes) {
        return new MigratedItem(Table.IDENTITY, "ACCT#" + id, "ENT#FINANCE_HARNESS", attributes);
    }

    private static List<MigratedItem> plus(List<MigratedItem> items, MigratedItem... more) {
        List<MigratedItem> out = new ArrayList<>(items);
        out.addAll(List.of(more));
        return out;
    }

    @Test
    void 멈추는_종류가_하나라도_있으면_아무_계정도_되돌리지_않는다() {
        Map<IdentityItemKind, MigratedItem> stops = Map.of(
                IdentityItemKind.UNKNOWN, new MigratedItem(Table.IDENTITY, "NEWKIND#1", "X", Map.of()),
                IdentityItemKind.REVOKE_PENDING_OPEN,
                new MigratedItem(Table.IDENTITY, "REVOKE_PENDING#" + ANN, "REVOKE", Map.of()),
                IdentityItemKind.FINANCE_ENTITLEMENT_NOT_GRANTED, finance(ANN, Map.of("state", "LATER")));
        // 새 STOP 종류를 추가하면 여기에도 예를 넣어야 한다.
        assertThat(stops.keySet()).containsExactlyInAnyOrderElementsOf(Arrays.stream(IdentityItemKind.values())
                .filter(kind -> kind.disposition() == IdentityItemKind.Disposition.STOP).toList());
        stops.forEach((kind, item) -> assertStopped(reverse(plus(forward(sample()).items(), item)), kind));
    }

    @Test
    void 회수된_Finance_자격이_있으면_아무_계정도_되돌리지_않는다() {
        ReverseResult rev = reverse(plus(forward(sample()).items(), finance(ANN, Map.of("state", "REVOKED",
                "grantedAt", 1_700_000_000L, "revokedAt", 1_700_000_500L, "source", "finance-reference"))));

        assertStopped(rev, null);
        assertThat(rev.issues()).extracting(i -> i.attribute()).containsExactly("ENT#FINANCE_HARNESS");
    }

    // ---- Finance 이용 자격(계약 부록 M.2, 매핑 명세 §1.2b) ----

    private static final long GRANTED_MICROS = 1_700_000_400_654_321L;

    private static Snapshot withFinance(String subject) {
        Snapshot base = sample();
        List<ExternalRow> externals = new ArrayList<>(base.externals());
        externals.add(new ExternalRow(ANN, "finance-reference", subject, GRANTED_MICROS));
        return new Snapshot(base.accounts(), base.credentials(), externals);
    }

    private static RevocationList confirmed(Revocation... revocations) {
        return new RevocationList.Confirmed(List.of(revocations));
    }

    private static ConversionResult forward(Snapshot snapshot, RevocationList list) {
        return new IdentityItemConverter(KEYER).convert(snapshot, list);
    }

    private static boolean verified(Snapshot source, ConversionResult result, RevocationList list) {
        return new IdentityMigrationVerifier(KEYER).verify(source, result, list).passed();
    }

    private static List<MigratedItem> entitlements(ConversionResult result) {
        return result.items().stream().filter(i -> "ENT#FINANCE_HARNESS".equals(i.sk())).toList();
    }

    @Test
    void Finance_자격은_계약의_값으로_옮기고_왕복하면_원천과_같다() {
        Snapshot source = withFinance(ANN.toString());
        ConversionResult fwd = forward(source, confirmed());

        assertThat(fwd.issues()).isEmpty();
        assertThat(entitlements(fwd)).containsExactly(finance(ANN, Map.of("state", "GRANTED",
                "grantedAt", 1_700_000_400L, "grantedAtMicros", GRANTED_MICROS, "source", "finance-reference")));
        assertThat(fwd.items()).as("외부 연결 항목은 만들지 않는다").noneMatch(i -> i.pk().startsWith("EXT#finance"));
        assertThat(verified(source, fwd, confirmed())).isTrue();

        ReverseResult rev = reverse(fwd.items());
        assertThat(rev.passed()).as("%s", rev.issues()).isTrue();
        assertThat(rev.financeRevocations()).isEmpty();
        assertThat(rev.snapshot().externals()).containsExactlyInAnyOrderElementsOf(source.externals());
        assertThat(forward(rev.snapshot(), confirmed()).items()).containsExactlyInAnyOrderElementsOf(fwd.items());
    }

    @Test
    void Finance_행의_subject가_계정_UUID와_다르면_자격을_만들지_않고_보고한다() {
        for (String subject : Arrays.asList(BOB.toString(), ANN.toString().toUpperCase() + " ", "", null)) {
            Snapshot source = withFinance(subject);
            ConversionResult fwd = forward(source, confirmed());

            assertThat(entitlements(fwd)).as("%s", subject).isEmpty();
            assertThat(fwd.issues()).as("%s", subject).singleElement().satisfies(issue -> {
                assertThat(issue.code()).isEqualTo(Code.ATTRIBUTE_MISMATCH);
                assertThat(issue.attribute()).isEqualTo("provider_subject");
                assertThat(issue.accountIds()).containsExactly(ANN.toString());
            });
            assertThat(verified(source, fwd, confirmed())).isFalse();
        }
    }

    @Test
    void 회수_목록을_확인하지_못했으면_Finance_자격을_옮기지_않는다() {
        Snapshot source = withFinance(ANN.toString());
        ConversionResult fwd = forward(source);

        assertThat(entitlements(fwd)).isEmpty();
        assertThat(fwd.issues()).extracting(i -> i.code()).containsExactly(Code.REVOCATION_NOT_PRESERVED);
        assertThat(verified(source, forward(source, confirmed()), new RevocationList.NotConfirmed())).isFalse();
    }

    @Test
    void Finance_행이_없는_계정에는_자격을_만들지_않고_있으면_검증이_실패한다() {
        ConversionResult fwd = forward(sample(), confirmed());
        assertThat(entitlements(fwd)).isEmpty();

        ConversionResult extra = new ConversionResult(plus(fwd.items(), finance(BOB, Map.of("state", "GRANTED",
                "grantedAt", 1L, "grantedAtMicros", 1_000_000L, "source", "finance-reference"))),
                fwd.issues(), fwd.acceptedAccountIds());
        assertThat(verified(sample(), extra, confirmed())).isFalse();
    }

    /** 이전 → 회수 → 역변환 → 재이전. 어느 단계에서도 회수된 자격이 GRANTED나 Aurora 행으로 돌아오지 않는다. */
    @Test
    void 회수된_Finance_자격은_역변환과_재이전에서_되살아나지_않는다() {
        Snapshot aurora = withFinance(ANN.toString());
        List<MigratedItem> revoked = mutate(forward(aurora, confirmed()).items(),
                i -> "ENT#FINANCE_HARNESS".equals(i.sk()),
                i -> i.with("state", "REVOKED").with("revokedAt", 1_700_000_500L));

        ReverseResult rev = reverse(revoked);
        assertStopped(rev, IdentityItemKind.FINANCE_ENTITLEMENT_NOT_GRANTED);
        assertThat(rev.financeRevocations()).containsExactly(new Revocation(ANN, 1_700_000_500L));

        // Aurora에는 원본 행이 남아 있다. 보고된 목록을 먼저 적용하면 재이전해도 회수 상태다.
        RevocationList list = new RevocationList.Confirmed(rev.financeRevocations());
        ConversionResult again = forward(aurora, list);
        assertThat(again.issues()).isEmpty();
        assertThat(entitlements(again)).singleElement().satisfies(item -> {
            assertThat(item.attribute("state")).isEqualTo("REVOKED");
            assertThat(item.attribute("revokedAt")).isEqualTo(1_700_000_500L);
        });
        assertThat(verified(aurora, again, list)).isTrue();
        assertThat(verified(aurora, forward(aurora, confirmed()), list)).as("GRANTED로 옮긴 결과는 거부한다").isFalse();
        assertStopped(reverse(again.items()), IdentityItemKind.FINANCE_ENTITLEMENT_NOT_GRANTED);
    }

    @Test
    void 회수_흔적이_있거나_모르는_모양의_Finance_자격은_되돌리지_않는다() {
        Map<String, Object> granted = Map.of("state", "GRANTED", "grantedAt", 1_700_000_400L,
                "grantedAtMicros", GRANTED_MICROS, "source", "finance-reference");
        MigratedItem item = finance(ANN, granted);
        for (MigratedItem bad : List.of(item.with("revokedAt", 1L), item.with("state", "granted"), item.without("state"),
                item.without("source"), item.with("source", "other"), item.with("extra", 1L), item.without("grantedAt"),
                item.with("grantedAtMicros", 5L), finance(GHOST, granted))) {
            ReverseResult rev = reverse(plus(forward(sample()).items(), bad));
            assertThat(rev.passed()).as("%s", bad.attributes()).isFalse();
            assertThat(rev.snapshot().externals()).as("%s", bad.attributes())
                    .noneMatch(e -> "finance-reference".equals(e.provider()));
        }
    }

    private static final Revocation ANN_REVOKED = new Revocation(ANN, 1_700_000_500L);
    private static final IdentityReverseItemConverter.ExistingRows EMPTY =
            new IdentityReverseItemConverter.ExistingRows.ConfirmedEmpty();

    /** 회수 전 시점으로 복원하면 회수 흔적 없는 GRANTED가 돌아온다. 목록만이 회수를 안다. */
    @Test
    void 회수_전_백업을_복원한_GRANTED는_회수_목록에_있으면_되돌리지_않는다() {
        List<MigratedItem> restored = forward(withFinance(ANN.toString()), confirmed()).items();

        ReverseResult rev = reverse(restored, EMPTY, confirmed(ANN_REVOKED));

        assertStopped(rev, null);
        assertThat(rev.issues()).containsExactly(IdentityMigrationModel.Issue.of(Code.REVOCATION_NOT_PRESERVED,
                "ENT#FINANCE_HARNESS", ANN.toString()));
        assertThat(reverse(restored, EMPTY, confirmed(new Revocation(BOB, 1L))).passed()).as("다른 계정의 회수").isTrue();
    }

    @Test
    void 회수_목록을_확인하지_못했으면_역변환을_멈춘다() {
        assertStopped(reverse(forward(withFinance(ANN.toString()), confirmed()).items(), EMPTY,
                new RevocationList.NotConfirmed()), null);
        assertStopped(reverse(forward(sample()).items(), EMPTY, new RevocationList.NotConfirmed()), null);
    }

    @Test
    void 되돌린_결과에_없는_Aurora_Finance_행이_남아_있으면_실패한다() {
        List<ExternalRow> rows = withFinance(ANN.toString()).externals().stream()
                .filter(e -> "finance-reference".equals(e.provider())).toList();
        var existing = new IdentityReverseItemConverter.ExistingRows.AllRows(Set.of(ANN, BOB), List.of(), rows);

        ReverseResult left = reverse(forward(sample()).items(), existing, confirmed());
        assertThat(left.passed()).isFalse();
        assertThat(left.issues()).containsExactly(IdentityMigrationModel.Issue.of(Code.TARGET_ONLY_FINANCE_ROW,
                "external_identities", ANN.toString()));

        assertThat(reverse(forward(withFinance(ANN.toString()), confirmed()).items(), existing, confirmed()).passed())
                .as("같은 자격이 결과에 있으면 통과").isTrue();
    }

    @Test
    void 회수_목록의_계정이_원천에_없으면_정방향과_역변환이_모두_실패한다() {
        RevocationList wrong = confirmed(new Revocation(GHOST, 1_700_000_500L));
        Snapshot source = withFinance(ANN.toString());

        ConversionResult fwd = forward(source, wrong);
        assertThat(fwd.issues()).containsExactly(IdentityMigrationModel.Issue.of(Code.ORPHAN_REFERENCE,
                "finance_revocations", GHOST.toString()));
        assertThat(verified(source, fwd, wrong)).isFalse();
        assertThat(verified(source, forward(source, confirmed()), wrong)).as("변환이 빠뜨려도 검증이 잡는다").isFalse();
        assertStopped(reverse(forward(source, confirmed()).items(), EMPTY, wrong), null);
    }

    @Test
    void 회수된_계정에_자격_행만_없으면_실패로_보지_않고_건수로_남긴다() {
        ConversionResult fwd = forward(sample(), confirmed(ANN_REVOKED));

        assertThat(fwd.issues()).isEmpty();
        assertThat(entitlements(fwd)).isEmpty();
        assertThat(fwd.revokedWithoutFinanceRow()).isEqualTo(1);
        assertThat(verified(sample(), fwd, confirmed(ANN_REVOKED))).isTrue();
        assertThat(forward(withFinance(ANN.toString()), confirmed(ANN_REVOKED)).revokedWithoutFinanceRow()).isZero();
    }

    @Test
    void 불완전한_회수_목록은_확인된_목록으로_만들_수_없다() {
        assertThatThrownBy(() -> confirmed(new Revocation(ANN, null))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> confirmed(new Revocation(ANN, 1L), new Revocation(ANN, 2L)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertStopped(ReverseResult rev, IdentityItemKind kind) {
        assertThat(rev.passed()).as("%s", kind).isFalse();
        assertThat(rev.issues()).as("%s", kind).hasSize(1);
        assertThat(rev.snapshot()).as("%s", kind).isEqualTo(new Snapshot(List.of(), List.of(), List.of()));
    }

    private static boolean sameAs(ReverseResult rev, Snapshot expected) {
        return rev.passed() && rev.snapshot().equals(expected);
    }

    @Test
    void 정방향이_받은_항목을_역변환하고_다시_정방향하면_원래_항목과_같다() {
        ConversionResult fwd = forward(sample());
        ReverseResult rev = reverse(fwd.items());

        assertThat(rev.issues()).isEmpty();
        assertThat(rev.snapshot().accounts()).hasSize(2);
        ConversionResult again = forward(rev.snapshot());
        assertThat(again.issues()).isEmpty();
        assertThat(again.items()).containsExactlyInAnyOrderElementsOf(fwd.items());
    }

    @Test
    void 왕복은_이메일_정규화만_허용하고_마이크로초_시각을_포함한_나머지는_원천_그대로_보존한다() {
        // RPL-565: 시각 정밀도 손실을 없앴다. 허용 차이는 이메일 정규화뿐이다.
        Snapshot source = sample();
        ConversionResult fwd = forward(source);
        ReverseResult rev = reverse(fwd.items());
        Snapshot expected = canonical(source, fwd.acceptedAccountIds());

        assertThat(rev.passed()).isTrue();
        assertThat(rev.snapshot()).isEqualTo(expected);
    }

    @Test
    void 마이크로초가_있는_시각은_JPA에서_Dynamo를_거쳐_다시_JPA로_가도_그대로다() {
        // RPL-565 회귀: 밀리초·초 단위로 잘리던 결함. 소수 마이크로초(…123_456, …999_999)가 그대로 돌아와야 한다.
        Snapshot source = sample();
        ReverseResult rev = reverse(forward(source).items());

        assertThat(rev.passed()).as(rev.toString()).isTrue();
        AccountRow ann = rev.snapshot().accounts().stream().filter(a -> a.id().equals(ANN)).findFirst().orElseThrow();
        AccountRow bob = rev.snapshot().accounts().stream().filter(a -> a.id().equals(BOB)).findFirst().orElseThrow();
        ExternalRow google = rev.snapshot().externals().get(0);
        assertThat(ann.createdAtMicros()).isEqualTo(1_700_000_000_123_456L);
        assertThat(bob.createdAtMicros()).isEqualTo(1_700_000_200_999_999L);
        assertThat(bob.updatedAtMicros()).isEqualTo(1_700_000_200_000_000L);
        assertThat(google.createdAtMicros()).isEqualTo(1_700_000_300_500_000L);
    }

    @Test
    void 구_형식_항목은_초만_있으면_초_곱하기_10의6승으로_읽고_실패하지_않는다() {
        // 하위 호환: 마이크로초 보조 속성이 없는 항목(RPL-565 이전 정방향 산출)은 손실된 정밀도를 복원할 수 없으므로 초 단위로 읽는다.
        Snapshot source = sample();
        List<MigratedItem> stripped = new ArrayList<>();
        for (MigratedItem item : forward(source).items()) {
            Map<String, Object> attrs = new java.util.HashMap<>(item.attributes());
            attrs.keySet().removeIf(k -> k.endsWith(IdentityItemConverter.MICROS_SUFFIX));
            stripped.add(new MigratedItem(item.table(), item.pk(), item.sk(), attrs));
        }

        ReverseResult rev = reverse(stripped);

        assertThat(rev.passed()).as(rev.toString()).isTrue();
        AccountRow ann = rev.snapshot().accounts().stream().filter(a -> a.id().equals(ANN)).findFirst().orElseThrow();
        assertThat(ann.createdAtMicros()).isEqualTo(1_700_000_000_000_000L);
    }

    @Test
    void 런타임_updatedAt_갱신처럼_초만_바뀌고_Micros가_REMOVE되면_구_형식으로_정직하게_읽는다() {
        // RPL-565 MAJOR-1 회귀: 런타임 UpdateItem은 updatedAt(초)만 SET하고 updatedAtMicros를 REMOVE한다.
        // 낡은 Micros를 채택하지 않고 초 × 10^6으로 떨어져야 한다.
        ReverseResult rev = reverse(afterRuntimeUpdate(withUpdatedAt(sample(), ANN, 1_700_000_100_123_456L),
                ANN, 1_700_000_500L, true));

        assertThat(rev.passed()).as(rev.toString()).isTrue();
        AccountRow ann = rev.snapshot().accounts().stream().filter(a -> a.id().equals(ANN)).findFirst().orElseThrow();
        assertThat(ann.updatedAtMicros()).isEqualTo(1_700_000_500_000_000L);
    }

    @Test
    void 같은_초로_갱신되어도_REMOVE가_있으면_낡은_Micros를_채택하지_않는다() {
        ReverseResult rev = reverse(afterRuntimeUpdate(withUpdatedAt(sample(), ANN, 1_700_000_100_123_456L),
                ANN, 1_700_000_100L, true));

        assertThat(rev.passed()).as(rev.toString()).isTrue();
        AccountRow ann = rev.snapshot().accounts().stream().filter(a -> a.id().equals(ANN)).findFirst().orElseThrow();
        assertThat(ann.updatedAtMicros()).isEqualTo(1_700_000_100_000_000L).isNotEqualTo(1_700_000_100_123_456L);
    }

    @Test
    void 런타임이_초만_바꾸고_Micros를_REMOVE하지_않으면_TIME_MISMATCH로_계정을_뺀다() {
        // REMOVE 누락 시 나타나는 실패: 정상 계정이 롤백에서 빠지는 것을 시험으로 고정한다.
        ReverseResult rev = reverse(afterRuntimeUpdate(withUpdatedAt(sample(), ANN, 1_700_000_100_123_456L),
                ANN, 1_700_000_500L, false));

        assertThat(rev.passed()).isFalse();
        assertThat(rev.issues()).anySatisfy(issue -> assertThat(issue.code()).isEqualTo(Code.TIME_MISMATCH));
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));
    }

    @Test
    void 음수_epoch의_소수_마이크로초도_왕복에서_그대로_보존한다() {
        // 음수 초에서 floor 나눗셈이 틀리면 1초 어긋난다. -1.5초는 floor로 -2초, 마이크로초는 -1_500_000이다.
        Snapshot source = new Snapshot(
                List.of(new AccountRow(ANN, "ACTIVE", ANN_EMAIL, -1_500_000L, -1_000_001L, 0L, null)),
                List.of(new CredentialRow(ANN, "ann-login", ANN_HASH, 0L)),
                List.of());
        ConversionResult fwd = forward(source);
        ReverseResult rev = reverse(fwd.items());

        assertThat(rev.passed()).as(rev.toString()).isTrue();
        assertThat(rev.snapshot().accounts().get(0).createdAtMicros()).isEqualTo(-1_500_000L);
        assertThat(rev.snapshot().accounts().get(0).updatedAtMicros()).isEqualTo(-1_000_001L);
        assertThat(forward(rev.snapshot()).items()).containsExactlyInAnyOrderElementsOf(fwd.items());
    }

    @Test
    void 마이크로초_보조_속성이_Long이_아니면_TIME_MISMATCH로_보고한다() {
        Snapshot snapshot = sample();
        List<MigratedItem> items = mutate(forward(snapshot).items(), profileOf(ANN),
                i -> i.with("createdAtMicros", "1700000000123456"));

        ReverseResult rev = reverse(items);

        assertThat(rev.passed()).isFalse();
        assertThat(rev.issues()).anySatisfy(issue -> assertThat(issue.code()).isEqualTo(Code.TIME_MISMATCH));
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));
    }

    /** 원천의 한 계정 updatedAt만 바꾼 스냅샷. */
    private static Snapshot withUpdatedAt(Snapshot base, UUID id, long updatedAtMicros) {
        List<AccountRow> accounts = base.accounts().stream()
                .map(a -> a.id().equals(id)
                        ? new AccountRow(a.id(), a.status(), a.primaryEmail(), a.createdAtMicros(), updatedAtMicros,
                                a.version(), a.devAiAccess())
                        : a)
                .toList();
        return new Snapshot(accounts, base.credentials(), base.externals());
    }

    /** 런타임 UpdateItem을 흉내 낸다: 상태 항목의 updatedAt(초)을 바꾸고, Micros는 REMOVE하거나 그대로 둔다. */
    private static List<MigratedItem> afterRuntimeUpdate(Snapshot source, UUID id, long newSeconds, boolean removeMicros) {
        List<MigratedItem> out = new ArrayList<>();
        for (MigratedItem item : forward(source).items()) {
            if (item.table() == Table.ACCOUNT_STATUS && id.toString().equals(item.pk())) {
                Map<String, Object> attrs = new java.util.HashMap<>(item.attributes());
                attrs.put("updatedAt", newSeconds);
                if (removeMicros) {
                    attrs.remove("updatedAtMicros");
                }
                out.add(new MigratedItem(item.table(), item.pk(), item.sk(), attrs));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    @Test
    void 마이크로초_보조_속성이_초_속성과_어긋나면_TIME_MISMATCH로_보고한다() {
        Snapshot source = sample();
        List<MigratedItem> items = mutate(forward(source).items(), profileOf(ANN),
                i -> i.with("createdAtMicros", 1_700_000_001_000_000L));

        ReverseResult rev = reverse(items);

        assertThat(rev.passed()).isFalse();
        assertThat(rev.issues()).anySatisfy(issue -> assertThat(issue.code()).isEqualTo(Code.TIME_MISMATCH));
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));
    }

    @Test
    void 버전_재발급번호_해시_devAiAccess_provider_subject가_달라지면_왕복은_실패한다() {
        Snapshot source = sample();
        ConversionResult fwd = forward(source);
        Snapshot expected = canonical(source, fwd.acceptedAccountIds());

        List<MigratedItem> version = mutate(fwd.items(),
                i -> i.table() == Table.ACCOUNT_STATUS && BOB.toString().equals(i.pk()),
                i -> i.with("version", 9L));
        assertThat(sameAs(reverse(version), expected)).isFalse();

        List<MigratedItem> revision = mutate(fwd.items(),
                i -> i.table() == Table.IDENTITY && ("ACCT#" + BOB).equals(i.pk()) && "CRED#PASSWORD".equals(i.sk()),
                i -> i.with("credentialRevision", 7L));
        assertThat(sameAs(reverse(revision), expected)).isFalse();

        List<MigratedItem> hash = mutate(fwd.items(),
                i -> i.table() == Table.IDENTITY && ("ACCT#" + ANN).equals(i.pk()) && "CRED#PASSWORD".equals(i.sk()),
                i -> i.with("passwordHash", "$2a$CHANGED"));
        assertThat(sameAs(reverse(hash), expected)).isFalse();

        List<MigratedItem> devAi = mutate(fwd.items(),
                i -> i.table() == Table.ACCOUNT_STATUS && BOB.toString().equals(i.pk()),
                i -> i.without("devAiAccess"));
        assertThat(sameAs(reverse(devAi), expected)).isFalse();

        List<MigratedItem> provider = mutate(fwd.items(),
                i -> i.table() == Table.IDENTITY && i.pk().startsWith("EXT#"),
                i -> new MigratedItem(i.table(), "EXT#github#synthetic-sub-1", i.sk(), i.attributes()));
        ReverseResult providerRev = reverse(provider);
        assertThat(providerRev.issues()).anySatisfy(v -> assertThat(v.code()).isEqualTo(Code.UNKNOWN_ENUM));
    }

    @Test
    void 거부된_계정은_역변환_결과에_없고_계정_수는_수락_집합과_같다() {
        Snapshot base = sample();
        Snapshot withdrawn = new Snapshot(
                List.of(base.accounts().get(0), new AccountRow(BOB, "WITHDRAWN", BOB_EMAIL, 1L, 1L, 0L, null)),
                base.credentials(), List.of(base.externals().get(0)));
        ConversionResult fwd = forward(withdrawn);
        ReverseResult rev = reverse(fwd.items());

        assertThat(fwd.acceptedAccountIds()).containsExactly(ANN);
        assertThat(rev.issues()).isEmpty();
        assertThat(rev.snapshot().accounts()).hasSize(fwd.acceptedAccountIds().size());
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(BOB));
    }

    @Test
    void PROFILE이_없으면_그_계정을_MISSING_ITEM으로_보고하고_복원하지_않는다() {
        ConversionResult fwd = forward(sample());
        ReverseResult rev = reverse(dropped(fwd.items(), profileOf(ANN)));

        assertThat(rev.issues()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.MISSING_ITEM);
            assertThat(v.accountIds()).containsExactly(ANN.toString());
        });
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(ANN));
        assertThat(rev.snapshot().accounts()).anyMatch(a -> a.id().equals(BOB));
    }

    @Test
    void 상태_항목이_중복되면_DUPLICATE_KEY로_보고하고_그_계정을_복원하지_않는다() {
        ConversionResult fwd = forward(sample());
        List<MigratedItem> items = new ArrayList<>(fwd.items());
        items.add(new MigratedItem(Table.ACCOUNT_STATUS, BOB.toString(), null,
                Map.of("accountId", BOB.toString(), "accountStatus", "ACTIVE", "version", 1L, "updatedAt", 1L)));
        ReverseResult rev = reverse(items);

        assertThat(rev.issues()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.DUPLICATE_KEY);
            assertThat(v.accountIds()).contains(BOB.toString());
        });
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(BOB));
    }

    @Test
    void 계정이_없는_외부_계정_항목은_ORPHAN_REFERENCE로_보고하고_subject를_싣지_않는다() {
        ConversionResult fwd = forward(sample());
        List<MigratedItem> items = new ArrayList<>(fwd.items());
        items.add(new MigratedItem(Table.IDENTITY, "EXT#google#secret-orphan-sub", "OWNER",
                Map.of("accountId", GHOST.toString(), "createdAt", 1L)));
        ReverseResult rev = reverse(items);

        assertThat(rev.issues()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.ORPHAN_REFERENCE);
            assertThat(v.accountIds()).containsExactly(GHOST.toString());
        });
        assertThat(rev.issues().toString()).doesNotContain("secret-orphan-sub");
    }

    @Test
    void 시각이_문자열이면_TIME_MISMATCH로_보고하고_그_계정을_복원하지_않는다() {
        ConversionResult fwd = forward(sample());
        List<MigratedItem> items = mutate(fwd.items(), profileOf(BOB),
                i -> i.with("createdAt", "2023-11-14T22:13:20Z"));
        ReverseResult rev = reverse(items);

        assertThat(rev.issues()).anySatisfy(v -> {
            assertThat(v.code()).isEqualTo(Code.TIME_MISMATCH);
            assertThat(v.accountIds()).containsExactly(BOB.toString());
        });
        assertThat(rev.snapshot().accounts()).noneMatch(a -> a.id().equals(BOB));
    }

    @Test
    void 역변환의_보고와_결과_문자열에는_평문_이메일과_해시와_subject가_없다() {
        ConversionResult fwd = forward(sample());
        List<MigratedItem> items = mutate(fwd.items(), profileOf(BOB),
                i -> i.with("createdAt", "not-a-number"));
        ReverseResult rev = reverse(items);

        String rendered = rev.issues().toString() + rev.snapshot().toString();
        assertThat(rendered).doesNotContain(ANN_EMAIL).doesNotContain(BOB_EMAIL).doesNotContain(ANN_HASH)
                .doesNotContain("synthetic-sub-1").doesNotContain("SYNTHETIC-HASH");
    }

    @Test
    void 역변환기는_Spring_Bean이_아니고_DB나_AWS_경로를_갖지_않는다() throws Exception {
        assertThat(IdentityReverseItemConverter.class.getAnnotations()).isEmpty();

        String source = Files.readString(Path.of(
                "src/main/java/com/ranikunlabs/platform/identity/migration/IdentityReverseItemConverter.java"));
        assertThat(source)
                .doesNotContain("org.springframework")
                .doesNotContain("software.amazon")
                .doesNotContain("java.sql")
                .doesNotContain("javax.sql")
                .doesNotContain("jakarta.persistence")
                .doesNotContain("@Component")
                .doesNotContain("@Service")
                .doesNotContain("@Bean");
    }
}
