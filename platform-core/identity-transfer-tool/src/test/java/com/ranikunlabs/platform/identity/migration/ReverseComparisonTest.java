package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import java.util.Map;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 역변환 비교의 건수 규칙. 회원 값은 쓰지 않고 건수만 본다. */
class ReverseComparisonTest {

    private static AccountRow row(UUID id, String status, long version, long updatedAt) {
        return new AccountRow(id, status, "user@example.test", 1_700_000_000_000_000L, updatedAt, version, "NONE");
    }

    private static Snapshot snap(AccountRow... rows) {
        return new Snapshot(List.of(rows), List.of(), List.of());
    }

    @Test
    void identicalSnapshotsAreClean() {
        UUID a = UUID.randomUUID();
        ReverseComparison.Counts c = ReverseComparison.compare(snap(row(a, "ACTIVE", 1, 5)), snap(row(a, "ACTIVE", 1, 5)), Set.of());
        assertThat(c.clean()).isTrue();
        assertThat(c.fieldDiffTotal()).isZero();
    }

    @Test
    void aChangedVersionIsCountedAsOneFieldDiff() {
        UUID a = UUID.randomUUID();
        ReverseComparison.Counts c = ReverseComparison.compare(snap(row(a, "ACTIVE", 1, 5)), snap(row(a, "ACTIVE", 2, 5)), Set.of());
        assertThat(c.fieldDiffs()).containsEntry("버전", 1);
        assertThat(c.fieldDiffTotal()).isEqualTo(1);
        assertThat(c.copyUpdatedAtDiffs()).isZero();
        assertThat(c.clean()).isFalse();
    }

    @Test
    void anUpdatedAtOnlyChangeIsCountedSeparatelyAndIsNotClean() {
        UUID a = UUID.randomUUID();
        ReverseComparison.Counts c = ReverseComparison.compare(snap(row(a, "ACTIVE", 1, 5)), snap(row(a, "ACTIVE", 1, 6)), Set.of());
        assertThat(c.fieldDiffs()).containsEntry("갱신 시각", 1);
        assertThat(c.copyUpdatedAtDiffs()).isZero();
        assertThat(c.clean()).isFalse();
    }

    @Test
    void anUpdatedAtChangeOnACopyAccountIsCountedSeparately() {
        UUID a = UUID.randomUUID();
        ReverseComparison.Counts c = ReverseComparison.compare(snap(row(a, "ACTIVE", 1, 5)), snap(row(a, "ACTIVE", 1, 6)), Set.of(a));
        assertThat(c.fieldDiffs()).containsEntry("갱신 시각", 0);
        assertThat(c.copyUpdatedAtDiffs()).isEqualTo(1);
        assertThat(c.clean()).isFalse();
    }

    @Test
    void missingAndExtraAccountsAreCountedSeparately() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        ReverseComparison.Counts c = ReverseComparison.compare(snap(row(a, "ACTIVE", 1, 5)), snap(row(b, "ACTIVE", 1, 5)), Set.of());
        assertThat(c.missing()).isEqualTo(1);
        assertThat(c.extra()).isEqualTo(1);
        assertThat(c.clean()).isFalse();
    }

    @Test
    void anEmailDifferingOnlyInCaseIsNotAValueDiff() {
        UUID a = UUID.randomUUID();
        AccountRow src = new AccountRow(a, "ACTIVE", "User@Example.test", 1L, 5L, 1L, "NONE");
        AccountRow tgt = new AccountRow(a, "ACTIVE", "user@example.test", 1L, 5L, 1L, "NONE");
        ReverseComparison.Counts c = ReverseComparison.compare(new Snapshot(List.of(src), List.of(), List.of()),
                new Snapshot(List.of(tgt), List.of(), List.of()), Set.of());
        assertThat(c.fieldDiffs()).containsEntry("이메일", 0);
    }

    /** 사본 행 계정은 대상 PROFILE의 출처 표식(COPY)으로만 가려진다. 다른 표식이나 표식 없음은 사본이 아니다. */
    @Test
    void copyOriginIsReadFromThePlainProfileOnly() {
        UUID copy = UUID.randomUUID();
        UUID built = UUID.randomUUID();
        UUID none = UUID.randomUUID();
        List<IdentityMigrationModel.MigratedItem> items = List.of(
                new IdentityMigrationModel.MigratedItem(IdentityMigrationModel.Table.IDENTITY, "ACCT#" + copy, "PROFILE",
                        Map.of(IdentityTransferRunner.ORIGIN_ATTR, IdentityTransferRunner.ORIGIN_COPY)),
                new IdentityMigrationModel.MigratedItem(IdentityMigrationModel.Table.IDENTITY, "ACCT#" + built, "PROFILE",
                        Map.of(IdentityTransferRunner.ORIGIN_ATTR, "BUILT")),
                new IdentityMigrationModel.MigratedItem(IdentityMigrationModel.Table.IDENTITY, "ACCT#" + none, "PROFILE", Map.of()),
                new IdentityMigrationModel.MigratedItem(IdentityMigrationModel.Table.IDENTITY, "ACCT#" + copy, "CRED#PASSWORD",
                        Map.of(IdentityTransferRunner.ORIGIN_ATTR, IdentityTransferRunner.ORIGIN_COPY)));
        assertThat(IdentityTransferOperator.copyOriginAccounts(items)).containsExactly(copy);
    }
}
