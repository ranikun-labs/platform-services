package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityFullRecheck.RecheckReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemorySource;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.MemoryTarget;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunnerTest.TotalsOverride;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void sourceReadFailurePropagatesWithoutValues() {
        MemorySource failing = new MemorySource(IdentityTransferRunnerTest.sample());
        failing.failRead = true;

        assertThatThrownBy(() -> recheck(failing, new MemoryTarget()))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");
    }

    @Test
    void declaredTotalsFailureAtStartPropagatesWithoutValues() {
        Source failing = new Source() {
            @Override
            public Snapshot readPage(String after, int limit) {
                return new Snapshot(List.of(), List.of(), List.of());
            }

            @Override
            public Optional<SourceTotals> declaredTotals() {
                throw new IllegalStateException("total down 9@example.test");
            }
        };

        assertThatThrownBy(() -> recheck(failing, new MemoryTarget()))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 총수 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");
    }

    @Test
    void declaredTotalsFailureAtEndPropagatesWithoutValues() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemorySource delegate = new MemorySource(source);
        AtomicInteger calls = new AtomicInteger();
        Source failingEnd = new Source() {
            @Override
            public Snapshot readPage(String after, int limit) {
                return delegate.readPage(after, limit);
            }

            @Override
            public Optional<SourceTotals> declaredTotals() {
                if (calls.incrementAndGet() == 2) {
                    throw new IllegalStateException("total down 9@example.test");
                }
                return delegate.declaredTotals();
            }
        };

        assertThatThrownBy(() -> recheck(failingEnd, new MemoryTarget()))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 총수 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");
    }

    @Test
    void targetGetFailurePropagatesWithoutValues() {
        MemoryTarget failingGet = new MemoryTarget();
        failingGet.failGet = true;

        assertThatThrownBy(() -> recheck(new MemorySource(IdentityTransferRunnerTest.sample()), failingGet))
                .isInstanceOf(TransferException.class)
                .hasMessage("대상 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");
    }

    @Test
    void targetQueryFailurePropagatesWithoutValues() {
        MemoryTarget failingQuery = new MemoryTarget();
        failingQuery.failQuery = true;

        assertThatThrownBy(() -> recheck(new MemorySource(IdentityTransferRunnerTest.sample()), failingQuery))
                .isInstanceOf(TransferException.class)
                .hasMessage("대상 조회 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");
    }

    @Test
    void unsortedPageStopsTheRecheck() {
        Snapshot base = IdentityTransferRunnerTest.sample();
        AccountRow bob = base.accounts().get(1);
        AccountRow ann = base.accounts().get(0);
        Source unsorted = new Source() {
            @Override
            public Snapshot readPage(String after, int limit) {
                // BOB(2222…) 다음에 ANN(1111…)이 와서 순서가 거꾸로다.
                return after.isEmpty()
                        ? new Snapshot(List.of(bob, ann),
                                base.credentials().stream().filter(c -> c.accountId().equals(ANN) || c.accountId().equals(BOB)).toList(),
                                base.externals())
                        : new Snapshot(List.of(), List.of(), List.of());
            }

            @Override
            public Optional<SourceTotals> declaredTotals() {
                return Optional.of(new SourceTotals(2, 2, 1));
            }
        };

        assertThatThrownBy(() -> recheck(unsorted, new MemoryTarget()))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 정렬 위반: 계정 순서가 커서보다 뒤가 아니다");
    }

    @Test
    void rejectedAccountMakesRecheckIncompleteEvenWhenCountsMatch() {
        Snapshot base = IdentityTransferRunnerTest.sample();
        AccountRow withdrawn = new AccountRow(BOB, "WITHDRAWN", "bob@example.test", 1_700_000_200_999_999L,
                1_700_000_200_000_000L, 1L, "GRANTED");
        Snapshot withdrawnBob = new Snapshot(
                base.accounts().stream().map(a -> a.id().equals(BOB) ? withdrawn : a).toList(),
                base.credentials(), base.externals());
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(base));

        RecheckReport report = recheck(new MemorySource(withdrawnBob), target);

        assertThat(report.accountsRead()).isEqualTo(3L);
        assertThat(report.findings()).containsKey("REJECTED.UNKNOWN_ENUM");
        assertThat(report.complete()).isFalse();
    }

    // 계약 3.18(G-5): 대상 전용 계정은 저장된 목록과 정확히 같은 요약값일 때만 정상이다.
    private static final UUID DAVE = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID EVE = UUID.fromString("55555555-5555-4555-8555-555555555555");

    private static final java.util.function.Function<List<MigratedItem>, String> DIGEST = items -> items.toString();

    private static MemoryTarget withDaveOnly() {
        Snapshot source = IdentityTransferRunnerTest.sample();
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(source));
        MigratedItem dave = new MigratedItem(Table.ACCOUNT_STATUS, DAVE.toString(), null,
                Map.of("accountId", DAVE.toString(), "accountStatus", "ACTIVE", "version", 1L));
        target.store.put(IdentityTransferRunnerTest.key(dave), dave);
        return target;
    }

    private static RecheckReport recheckWithList(MemoryTarget target, Map<String, String> expected) {
        return new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER, new MemorySource(IdentityTransferRunnerTest.sample()), target)
                .run(100, expected, DIGEST);
    }

    @Test
    void aTargetOnlyAccountInTheSavedListWithTheSameDigestIsNotAFinding() {
        MemoryTarget target = withDaveOnly();
        String digest = DIGEST.apply(target.scanAccountGroups().get(DAVE.toString()));

        RecheckReport report = recheckWithList(target, Map.of(DAVE.toString(), digest));

        assertThat(report.findings()).isEmpty();
        assertThat(report.complete()).isTrue();
    }

    @Test
    void aTargetOnlyAccountWhoseDigestChangedIsAFinding() {
        MemoryTarget target = withDaveOnly();

        RecheckReport report = recheckWithList(target, Map.of(DAVE.toString(), "digest-saved-before"));

        assertThat(report.findings()).containsExactly(Map.entry("TARGET_ONLY_CHANGED", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void aTargetOnlyAccountNotInTheListIsAFinding() {
        MemoryTarget target = withDaveOnly();

        RecheckReport report = recheckWithList(target, Map.of());

        assertThat(report.findings()).containsExactly(Map.entry("TARGET_ONLY_ACCOUNT", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void aListedAccountThatIsNoLongerTargetOnlyIsAFinding() {
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(IdentityTransferRunnerTest.sample()));

        RecheckReport report = recheckWithList(target, Map.of(EVE.toString(), "digest-of-a-vanished-account"));

        assertThat(report.findings()).containsExactly(Map.entry("TARGET_ONLY_MISSING", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void aMissingListIsAFindingEvenWhenNoTargetOnlyAccountExists() {
        MemoryTarget target = new MemoryTarget();
        target.store.putAll(IdentityTransferRunnerTest.cleanRunStore(IdentityTransferRunnerTest.sample()));

        RecheckReport report = new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER,
                new MemorySource(IdentityTransferRunnerTest.sample()), target).run(100, null, DIGEST);

        assertThat(report.findings()).containsExactly(Map.entry("TARGET_ONLY_LIST_MISSING", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void aRunMarkedTargetOnlyAccountFailsEvenWhenTheListHoldsTheSameDigest() {
        MemoryTarget target = withDaveOnly();

        RecheckReport report = new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER,
                new MemorySource(IdentityTransferRunnerTest.sample()), target)
                .run(100, Map.of(DAVE.toString(), IdentityFullRecheck.RUN_MARKED_DIGEST), items -> IdentityFullRecheck.RUN_MARKED_DIGEST);

        assertThat(report.findings()).containsExactly(Map.entry("TARGET_ONLY_RUN_MARKED", 1L));
        assertThat(report.complete()).isFalse();
    }

    @Test
    void recheckFindsAFinanceChangeWhenTheRevocationListChangedAfterTheRun() {
        IdentityMigrationModel.Snapshot base = IdentityTransferRunnerTest.sample();
        java.util.List<IdentityMigrationModel.ExternalRow> rows = new java.util.ArrayList<>(base.externals());
        rows.add(new IdentityMigrationModel.ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), 1_700_000_300_500_000L));
        IdentityMigrationModel.Snapshot source = new IdentityMigrationModel.Snapshot(base.accounts(), base.credentials(), rows);
        MemoryTarget target = new MemoryTarget();
        new IdentityTransferRunner(IdentityTransferRunnerTest.KEYER, new MemorySource(source), target, new IdentityTransferRunnerTest.MemoryCheckpoint(),
                IdentityTransferRunner.DEFAULT_MAX_GROUP_ITEMS,
                () -> IdentityFinanceEntitlement.RevocationList.complete(java.util.Map.of()))
                .run(IdentityTransferRunner.Options.write("identity-transfer-runner/1",
                        IdentityTransferRunner.PreloadKind.OPERATING, java.util.List.of()));

        // 실행이 끝난 뒤 목록이 바뀌었다(ANN 회수). 재비교는 GRANTED 항목과 다른 판정을 차이로 잡아야 한다.
        RecheckReport changed = new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER, new MemorySource(source), target,
                () -> IdentityFinanceEntitlement.RevocationList.complete(java.util.Map.of(ANN, 1_700_000_400L))).run(100);
        assertThat(changed.complete()).isFalse();

        // 같은 목록이면 같은 항목으로 완료한다.
        RecheckReport same = new IdentityFullRecheck(IdentityTransferRunnerTest.KEYER, new MemorySource(source), target,
                () -> IdentityFinanceEntitlement.RevocationList.complete(java.util.Map.of())).run(100);
        assertThat(same.complete()).isTrue();
    }
}
