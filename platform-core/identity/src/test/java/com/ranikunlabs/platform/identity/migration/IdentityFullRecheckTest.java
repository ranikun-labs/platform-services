package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityFullRecheck.RecheckReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemorySource;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemoryTarget;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.TotalsOverride;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 전체 재비교 시험(RPL-601). 합성 값과 메모리 대체만 쓴다. 쓰기 호출이 0건임을 함께 본다. */
class IdentityFullRecheckTest {

    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID CAROL = UUID.fromString("33333333-3333-4333-8333-333333333333");

    private static RecheckReport recheck(Source source, MemoryTarget target) {
        return new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER, source, target).run(100);
    }

    private static Map<String, MigratedItem> copy(MemoryTarget target) {
        return Map.copyOf(target.store);
    }

    @Test
    void loadedTargetHasNoFindingsAndIsComplete() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));

        RecheckReport report = recheck(new MemorySource(source), target);

        assertThat(report.findings()).isEmpty();
        assertThat(report.accountsRead()).isEqualTo(3L);
        assertThat(report.complete()).isTrue();
    }

    @Test
    void sameCountButChangedValueIsFoundAsDiffers() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(IdentityTransferRunnerTest.key(bobStatus), bobStatus.with("version", 9L));
        int before = target.store.size();

        RecheckReport report = recheck(new MemorySource(source), target);

        assertThat(target.store).hasSize(before);
        assertThat(report.findings()).containsExactly(Map.entry("DIFFERS.ACCOUNT_STATUS/ID/-", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void missingAndTargetOnlyItemsAreCountedByKind() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        MigratedItem annProfile = target.get(Table.IDENTITY, "ACCT#" + ANN, "PROFILE").orElseThrow();
        target.store.remove(IdentityTransferRunnerTest.key(annProfile));
        MigratedItem extra = new MigratedItem(Table.IDENTITY, "LOGIN#extra-login", "OWNER",
                Map.of("accountId", CAROL.toString()));
        target.store.put(IdentityTransferRunnerTest.key(extra), extra);

        RecheckReport report = recheck(new MemorySource(source), target);

        assertThat(report.findings())
                .containsEntry("MISSING.IDENTITY/ACCT#/PROFILE", 1L)
                .containsEntry("TARGET_ONLY.IDENTITY/LOGIN#/OWNER", 1L)
                .hasSize(2);
        assertThat(report.toString()).doesNotContain("extra-login").doesNotContain("@example.test");
    }

    @Test
    void recheckNeverWritesOrDeletes() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        target.failWriteAt = 1; // 쓰기가 호출되면 실패하도록 해 두고, 호출 자체가 없는지 본다.
        Map<String, MigratedItem> before = copy(target);

        recheck(new MemorySource(source), target);
        RecheckReport empty = recheck(new MemorySource(source), new MemoryTarget());

        assertThat(target.writeCalls).isZero();
        assertThat(target.deleteCalls).isZero();
        assertThat(copy(target)).isEqualTo(before);
        assertThat(empty.complete()).isFalse();
        assertThat(empty.findings()).containsKey("MISSING.IDENTITY/ACCT#/PROFILE");
    }

    @Test
    void missingDeclaredTotalsIsNeverComplete() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        MemorySource delegate = new MemorySource(source);
        Source noTotals = new Source() {
            @Override
            public Snapshot readPage(String after, int limit) {
                return delegate.readPage(after, limit);
            }
        };

        RecheckReport report = recheck(noTotals, target);

        assertThat(report.findings()).isEmpty();
        assertThat(report.complete()).isFalse();
    }

    @Test
    void truncatedSourceIsNotComplete() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        Source truncated = new Source() {
            @Override
            public Snapshot readPage(String after, int limit) {
                return after.isEmpty()
                        ? new Snapshot(List.of(source.accounts().get(0)), List.of(source.credentials().get(0)),
                                List.of(source.externals().get(0)))
                        : new Snapshot(List.of(), List.of(), List.of());
            }

            @Override
            public Optional<SourceTotals> declaredTotals() {
                return Optional.of(new SourceTotals(3, 3, 1));
            }
        };

        RecheckReport report = recheck(truncated, target);

        assertThat(report.accountsRead()).isEqualTo(1L);
        assertThat(report.complete()).isFalse();
    }

    @Test
    void sourceChangedDuringRecheckIsNotComplete() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        TotalsOverride changing = new TotalsOverride(source, new SourceTotals(3, 3, 1), new SourceTotals(4, 3, 1));

        RecheckReport report = recheck(changing, target);

        assertThat(report.findings()).isEmpty();
        assertThat(report.complete()).isFalse();
    }
}
