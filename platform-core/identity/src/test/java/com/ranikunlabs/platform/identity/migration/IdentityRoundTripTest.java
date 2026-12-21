package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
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

/**
 * RPL-565 역방향 변환(DynamoDB 항목 → PostgreSQL 모양) 왕복 시험. 합성 데이터만 쓴다. 실제 DB·AWS를 쓰지 않는다.
 *
 * <p>문서 모순을 드러내는 시험: 설계 §7.2는 "손실 없이 왕복"이라고 쓰지만, 정방향은 마이크로초를 버리고(V-01, #127)
 * 이메일을 정규화한다. 그래서 왕복 기준(canonical)은 초 단위 내림과 이메일 정규화 두 가지만 허용한다.
 * 문서 정정은 이번 범위 밖이며 Main이 후속 처리한다.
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
        return new IdentityReverseItemConverter().reverse(items);
    }

    /** 왕복 기준. 시각은 초 단위 내림, 이메일은 정규화만 적용한다. 그 밖의 값은 원천 그대로다. */
    private static Snapshot canonical(Snapshot source, Set<UUID> accepted) {
        List<AccountRow> accounts = source.accounts().stream()
                .filter(a -> accepted.contains(a.id()))
                .map(a -> new AccountRow(a.id(), a.status(), DevAiEmail.normalize(a.primaryEmail()).orElseThrow(),
                        floorMicros(a.createdAtMicros()), floorMicros(a.updatedAtMicros()), a.version(), a.devAiAccess()))
                .sorted((x, y) -> x.id().toString().compareTo(y.id().toString()))
                .toList();
        List<CredentialRow> credentials = source.credentials().stream()
                .filter(c -> accepted.contains(c.accountId()))
                .sorted((x, y) -> x.accountId().toString().compareTo(y.accountId().toString()))
                .toList();
        List<ExternalRow> externals = source.externals().stream()
                .filter(e -> accepted.contains(e.accountId()) && "google".equals(e.provider())
                        && e.providerSubject() != null && !e.providerSubject().isBlank())
                .map(e -> new ExternalRow(e.accountId(), e.provider(), e.providerSubject(), floorMicros(e.createdAtMicros())))
                .sorted((x, y) -> x.accountId().toString().compareTo(y.accountId().toString()))
                .toList();
        return new Snapshot(accounts, credentials, externals);
    }

    private static long floorMicros(long micros) {
        return Math.floorDiv(micros, 1_000_000L) * 1_000_000L;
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
    void 왕복은_초_내림과_이메일_정규화만_허용하고_나머지는_원천_그대로_보존한다() {
        // 문서 모순: §7.2는 "손실 없이 왕복"이라 하지만 V-01은 마이크로초를 버리고 이메일을 정규화한다.
        // 이 시험은 실제 허용 차이를 canonical로 고정한다. 문서 정정은 Main 후속 처리 범위다.
        Snapshot source = sample();
        ConversionResult fwd = forward(source);
        ReverseResult rev = reverse(fwd.items());
        Snapshot expected = canonical(source, fwd.acceptedAccountIds());

        assertThat(rev.passed()).isTrue();
        assertThat(rev.snapshot()).isEqualTo(expected);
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
