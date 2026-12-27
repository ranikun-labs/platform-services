package com.ranikunlabs.platform.identity.migration;

import static org.mockito.Mockito.spy;

import static org.mockito.Mockito.doThrow;

import static org.mockito.Mockito.doCallRealMethod;

import static org.mockito.ArgumentMatchers.anyString;

import static org.mockito.ArgumentMatchers.anyList;

import static org.mockito.ArgumentMatchers.anyInt;

import static org.assertj.core.api.Assertions.catchThrowable;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Checkpoint;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore.RunInfo;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.WriteConditionFailed;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Outcome;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RollbackReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-601 이관 실행 틀 시험. 합성 값과 메모리 대체 저장소만 쓴다. 실제 PostgreSQL·DynamoDB·AWS를 쓰지 않는다.
 */
class IdentityTransferRunnerTest {

    private static final String VERSION = "identity-transfer-runner/1";
    static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID CAROL = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final String ANN_EMAIL = "ann@example.test";
    private static final String BOB_EMAIL = "  Bob@Example.TEST ";
    private static final String CAROL_EMAIL = "carol@example.test";
    private static final String ANN_HASH = "$2a$SYNTHETIC-HASH-ANN";
    private static final String ANN_LOGIN = "ann-login";
    private static final String ANN_SUBJECT = "synthetic-sub-1";
    private static final long ANN_CREATED_MICROS = 1_700_000_000_123_456L;
    static final EmailIndexKeyer KEYER = keyer();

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

    /** 계정 3개(ANN은 외부 계정 1개). 항목 수는 계정당 상태 1 + 식별 4, 외부 계정당 2 = 17개다. */
    static Snapshot sample() {
        List<AccountRow> accounts = List.of(
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, null),
                new AccountRow(BOB, "INACTIVE", BOB_EMAIL, 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "GRANTED"),
                new AccountRow(CAROL, "SUSPENDED", CAROL_EMAIL, 1_700_000_250_000_000L, 1_700_000_250_000_000L, 2L, null));
        List<CredentialRow> credentials = List.of(
                new CredentialRow(ANN, ANN_LOGIN, ANN_HASH, 0L),
                new CredentialRow(BOB, "bob-login", "$2a$SYNTHETIC-HASH-BOB", 2L),
                new CredentialRow(CAROL, "carol-login", "$2a$SYNTHETIC-HASH-CAROL", 0L));
        List<ExternalRow> externals = List.of(new ExternalRow(ANN, "google", ANN_SUBJECT, 1_700_000_300_500_000L));
        return new Snapshot(accounts, credentials, externals);
    }

    private static Snapshot withAccounts(List<AccountRow> accounts, List<CredentialRow> credentials,
                                         List<ExternalRow> externals) {
        return new Snapshot(accounts, credentials, externals);
    }

    private static Snapshot replaceAccount(Snapshot base, AccountRow replacement) {
        List<AccountRow> accounts = base.accounts().stream()
                .map(a -> a.id().equals(replacement.id()) ? replacement : a).toList();
        return withAccounts(accounts, base.credentials(), base.externals());
    }

    private static IdentityTransferRunner runner(Snapshot source, MemoryTarget target, MemoryCheckpoint checkpoint) {
        return new IdentityTransferRunner(KEYER, new MemorySource(source), target, checkpoint);
    }

    /** 깨끗한 한 번 실행 뒤의 내용. 실행 표식은 실행마다 달라 뺀다(표식은 rr1에서 따로 본다). */
    static Map<String, MigratedItem> cleanRunStore(Snapshot source) {
        MemoryTarget clean = new MemoryTarget();
        runner(source, clean, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        return withoutRunMarkers(clean.store);
    }

    /** 실행 표식 속성만 뺀 내용. 실행마다 표식 값이 달라서 내용 비교에서 뺀다. */
    static Map<String, MigratedItem> withoutRunMarkers(Map<String, MigratedItem> store) {
        Map<String, MigratedItem> out = new LinkedHashMap<>();
        store.forEach((k, v) -> out.put(k, IdentityTransferRunner.withoutRunMarker(v)));
        return out;
    }

    private static void seedAccount(MemoryTarget target, Map<String, MigratedItem> from, UUID id) {
        for (MigratedItem item : from.values()) {
            if (MemoryTarget.owns(item, id.toString())) {
                target.store.put(key(item), item);
            }
        }
    }

    @Test
    void t1_dryRunNeverWritesDeletesOrSavesCheckpointAndIgnoresCheckpoint() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("zzz", 99L, "other-version", Map.of());
        RunResult result = runner(sample(), target, checkpoint).run(Options.dryRun(VERSION));

        assertThat(target.writeCalls).isZero();
        assertThat(target.deleteCalls).isZero();
        assertThat(checkpoint.saveCalls).isZero();
        assertThat(checkpoint.loadCalls).isZero();
        assertThat(target.store).isEmpty();
        assertThat(result.report().dryRun()).isTrue();
        assertThat(result.report().readFromStart()).isTrue();
        assertThat(result.report().processedThisRun()).isEqualTo(3L);
        assertThat(result.report().count(Outcome.WOULD_WRITE)).isEqualTo(3);
        assertThat(result.report().switchable()).isFalse();
        assertThat(result.createdItems()).isEmpty();
    }

    @Test
    void t2_forwardThenReverseRestoresEachAccount() {
        MemoryTarget target = new MemoryTarget();
        runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        IdentityReverseItemConverter.ReverseResult back = new IdentityReverseItemConverter()
                .reverse(List.copyOf(target.store.values()));

        assertThat(back.passed()).as("역방향 issues").isTrue();
        assertThat(back.snapshot().accounts()).containsExactlyInAnyOrder(
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL.toLowerCase(), ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, null),
                new AccountRow(BOB, "INACTIVE", "bob@example.test", 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "GRANTED"),
                new AccountRow(CAROL, "SUSPENDED", CAROL_EMAIL, 1_700_000_250_000_000L, 1_700_000_250_000_000L, 2L, null));
        assertThat(back.snapshot().credentials()).hasSize(3);
    }

    @Test
    void t3_microsecondsKeptWithAuxAttributeAndFlooredWithout() {
        MemoryTarget target = new MemoryTarget();
        runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(accountCreatedMicros(target)).containsEntry(ANN.toString(), ANN_CREATED_MICROS);

        MigratedItem profile = target.get(Table.IDENTITY, "ACCT#" + ANN, "PROFILE").orElseThrow();
        target.store.put(key(profile), profile.without("createdAtMicros"));
        assertThat(accountCreatedMicros(target)).containsEntry(ANN.toString(), 1_700_000_000_000_000L);
    }

    @Test
    void t5_enumBoundariesAreRejectedWithoutWriting() {
        UUID withdrawn = UUID.fromString("44444444-4444-4444-8444-444444444444");
        UUID badProvider = UUID.fromString("55555555-5555-4555-8555-555555555555");
        UUID unknownDevAi = UUID.fromString("66666666-6666-4666-8666-666666666666");
        Snapshot base = sample();
        List<AccountRow> accounts = new ArrayList<>(base.accounts());
        accounts.add(new AccountRow(withdrawn, "WITHDRAWN", "dan@example.test", 1L, 1L, 0L, null));
        accounts.add(new AccountRow(badProvider, "ACTIVE", "eve@example.test", 1L, 1L, 0L, null));
        accounts.add(new AccountRow(unknownDevAi, "ACTIVE", "frank@example.test", 1L, 1L, 0L, "FROZEN"));
        List<CredentialRow> credentials = new ArrayList<>(base.credentials());
        credentials.add(new CredentialRow(withdrawn, "dan-login", "$2a$SYNTHETIC-HASH-DAN", 0L));
        credentials.add(new CredentialRow(badProvider, "eve-login", "$2a$SYNTHETIC-HASH-EVE", 0L));
        credentials.add(new CredentialRow(unknownDevAi, "frank-login", "$2a$SYNTHETIC-HASH-FRANK", 0L));
        List<ExternalRow> externals = new ArrayList<>(base.externals());
        externals.add(new ExternalRow(badProvider, "kakao", "synthetic-sub-eve", 1L));

        MemoryTarget target = new MemoryTarget();
        RunResult result = runner(withAccounts(accounts, credentials, externals), target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        for (UUID rejected : List.of(withdrawn, badProvider, unknownDevAi)) {
            assertThat(outcomeOf(result, rejected)).isEqualTo(Outcome.REJECTED);
            assertThat(reasonsOf(result, rejected)).contains("UNKNOWN_ENUM");
            assertThat(target.store.keySet().stream().noneMatch(k -> k.contains(rejected.toString()))).isTrue();
        }
        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
    }

    @Test
    void t7_rerunIsIdempotentAndCompletedRerunKeepsCumulativeCounts() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> firstStore = new LinkedHashMap<>(target.store);
        int firstWrites = target.writeCalls;

        RunResult rerun = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(target.writeCalls).isEqualTo(firstWrites);
        assertThat(target.store).isEqualTo(firstStore);
        assertThat(target.store).hasSize(17);
        // 완료 뒤 재실행은 이번 실행에서 0건을 읽지만, 누적 결과는 남아 있고 전환 가능으로 보지 않는다.
        assertThat(rerun.report().readFromStart()).isTrue();
        assertThat(rerun.report().processedThisRun()).isEqualTo(3L);
        assertThat(rerun.report().cumulative(Outcome.ALREADY_LOADED)).isEqualTo(3L);
        assertThat(rerun.report().cumulative(Outcome.WRITTEN)).isZero();
        // 끝까지 다시 비교했고 전부 이미 적재돼 있으므로 전환 가능이다. 이전 값(거짓)은 MINOR-4 결함을 고정하고 있었다.
        assertThat(rerun.report().switchable()).isTrue();
    }

    @Test
    void t7_switchableOnlyWhenWholeSourceReadAndAllAlreadyLoaded() {
        Snapshot source = sample();
        MemoryTarget loaded = new MemoryTarget();
        loaded.store.putAll(cleanRunStore(source));
        assertThat(runner(source, loaded, new MemoryCheckpoint()).run(Options.dryRun(VERSION)).report().switchable())
                .isTrue();

        MemoryTarget empty = new MemoryTarget();
        assertThat(runner(source, empty, new MemoryCheckpoint()).run(Options.dryRun(VERSION)).report().switchable())
                .isFalse();

        Snapshot nothing = withAccounts(List.of(), List.of(), List.of());
        assertThat(runner(nothing, new MemoryTarget(), new MemoryCheckpoint()).run(Options.dryRun(VERSION))
                .report().switchable()).isFalse();
    }

    @Test
    void t12_truncatedSourceWithoutDeclaredTotalsIsNeverSwitchable() {
        // 원천이 앞쪽 계정 하나만 주고 끝을 알린다. 원천에는 계정이 3개 있을 수 있으므로 완료가 아니다(총수를 모르면 fail-closed).
        Snapshot source = sample();
        MemoryTarget loaded = new MemoryTarget();
        loaded.store.putAll(cleanRunStore(source));
        Source truncated = (after, limit) -> after.isEmpty()
                ? new Snapshot(List.of(source.accounts().get(0)), List.of(source.credentials().get(0)),
                        List.of(source.externals().get(0)))
                : new Snapshot(List.of(), List.of(), List.of());

        RunResult result = new IdentityTransferRunner(KEYER, truncated, loaded, new MemoryCheckpoint())
                .run(Options.dryRun(VERSION));

        assertThat(result.report().count(Outcome.ALREADY_LOADED)).isEqualTo(1);
        assertThat(result.report().switchable()).isFalse();
    }

    @Test
    void t13_completeNeedsEveryDeclaredRowKindRead() {
        Snapshot source = sample();
        MemoryTarget clean = new MemoryTarget();
        RunResult ok = runner(source, clean, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(ok.report().complete()).isTrue();

        // 계정 3개는 모두 쓰이지만, 원천은 자격 증명 4개를 알린다. 종류별 읽기 개수가 맞지 않으므로 완료가 아니다.
        MemoryTarget target = new MemoryTarget();
        // 점검의 두 번 읽기(0, 1)는 맞고, 실행이 읽는 총수(2, 3)는 자격 증명 4개다. 실행 판정의 원래 장면을 보존한다.
        RunResult short_ = new IdentityTransferRunner(KEYER, new SequenceTotals(source, List.of(
                new SourceTotals(3, 3, 1), new SourceTotals(3, 3, 1), new SourceTotals(3, 4, 1))),
                target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(short_.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(short_.report().complete()).isFalse();
        assertThat(short_.report().switchable()).isFalse();
    }

    @Test
    void t13_sourceChangedDuringRunIsNotComplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        // 점검의 두 번 읽기(0, 1)는 같게 두고, 실행의 시작·끝(2, 3)이 달라지게 한다.
        SequenceTotals changing = new SequenceTotals(source, List.of(new SourceTotals(3, 3, 1),
                new SourceTotals(3, 3, 1), new SourceTotals(3, 3, 1), new SourceTotals(4, 3, 1)));

        RunResult result = new IdentityTransferRunner(KEYER, changing, target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(result.report().declaredStart()).contains(new SourceTotals(3, 3, 1));
        assertThat(result.report().declaredEnd()).contains(new SourceTotals(4, 3, 1));
        assertThat(result.report().complete()).isFalse();
    }

    @Test
    void t13_resumeUsesCumulativeReadCountsAcrossCheckpoint() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.counts()).containsEntry("READ_ACCOUNT", 1L).containsEntry("READ_CREDENTIAL", 1L);

        target.failWriteAt = -1;
        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(resumed.report().cumulative(Outcome.WRITTEN)).isEqualTo(3L);
        assertThat(resumed.report().complete()).isTrue();
    }

    @Test
    void t13_checkpointWithoutReadCountsIsNotComplete() {
        // 읽기 개수를 남기지 않은 옛 체크포인트로 이어 하면, 앞 계정의 읽기가 빠진 것으로 보고 완료로 치지 않는다.
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        // 이전 실행이 ANN의 PROFILE과 상태 행만 쓴 상태다. 표식 earlier-run은 체크포인트의 실행 ID 목록에 있다.
        for (MigratedItem item : cleanRunStore(source).values()) {
            boolean annProfile = item.table() == Table.IDENTITY && ("ACCT#" + ANN).equals(item.pk())
                    && "PROFILE".equals(item.sk());
            boolean annStatus = item.table() == Table.ACCOUNT_STATUS && ANN.toString().equals(item.pk());
            if (annProfile || annStatus) {
                target.store.put(key(item), item.with("xferRunId", "earlier-run"));
            }
        }
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(ANN.toString(), 1L, VERSION, Map.of("ALREADY_LOADED", 1L),
                "memory-source", "memory-target", List.of("earlier-run"));

        RunResult resumed = runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(resumed.report().complete()).isFalse();
        assertThat(resumed.report().switchable()).isFalse();
    }

    @Test
    void t8_sourceOnlyRevokedRowsStayBlockedAcrossInterruptionAndResume() {
        // NOTE E: 원천만 회수되고 대상에 이전 실행 행이 남은 계정은 BLOCKED다. 중단과 재개를 거쳐도 BLOCKED 누적이 남는다.
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint first = new MemoryCheckpoint();
        runner(source, target, first).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Snapshot revokedAnn = replaceAccount(source,
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, "REVOKED"));
        int writes = target.writeCalls;
        MigratedItem annStatusBefore = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        // 시작 저장(1), ANN 처리 저장(2), BOB 처리 저장(3)에서 실패시킨다. ANN의 BLOCKED는 저장된 뒤다.
        MemoryCheckpoint rerun = new MemoryCheckpoint();
        rerun.saved = first.saved;
        rerun.failSaveAt = 3;

        assertThatThrownBy(() -> runner(revokedAnn, target, rerun)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        rerun.failSaveAt = -1;
        RunResult resumed = runner(revokedAnn, target, rerun)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(resumed.report().cumulative(Outcome.BLOCKED)).isEqualTo(1L);
        assertThat(resumed.report().complete()).isFalse();
        assertThat(target.writeCalls).isEqualTo(writes);
        assertThat(target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow()).isEqualTo(annStatusBefore);
    }

    @Test
    void t14_completeAndSwitchableDoNotDistinguishDryRunFromWrite() {
        // 문서화된 현재 동작(characterization): dry-run도 complete()가 참일 수 있고, 쓸 것이 없는 처음부터의 쓰기 실행도
        // switchable()이 참이다. switchable()은 dry-run 여부를 보지 않는다.
        Snapshot source = sample();
        MemoryTarget loaded = new MemoryTarget();
        loaded.store.putAll(cleanRunStore(source));

        RunResult dry = runner(source, loaded, new MemoryCheckpoint()).run(Options.dryRun(VERSION));
        assertThat(dry.report().complete()).isTrue();
        assertThat(dry.report().switchable()).isTrue();

        assertThatThrownBy(() -> runner(source, loaded, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class).hasMessageContaining("IDENTITY_KEY_OVERLAP");
    }

    @Test
    void t7_differentValueIsMismatchAndNeverRewritten() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        MigratedItem runtimeChanged = bobStatus.with("version", 9L);
        target.store.put(key(bobStatus), runtimeChanged);
        int writesBefore = target.writeCalls;

        RunResult result = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(outcomeOf(result, BOB)).isEqualTo(Outcome.MISMATCH);
        assertThat(target.writeCalls).isEqualTo(writesBefore);
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(runtimeChanged);
    }

    @Test
    void t7_partiallyPresentGroupIsMismatchAndNothingIsAddedToIt() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        seedAccount(target, cleanRunStore(source), ANN);
        target.store.values().removeIf(i -> i.table() == Table.IDENTITY && i.pk().equals("ACCT#" + ANN)
                && i.sk() != null && i.sk().startsWith("CRED#"));
        int annItemsBefore = (int) target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString())).count();

        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class).hasMessageContaining("IDENTITY_KEY_OVERLAP");
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString())).count())
                .isEqualTo(annItemsBefore);
    }

    @Test
    void t7_revokedSourceIsRejectedWhenTargetAbsentAndBlockedWhenTargetNotRevoked() {
        Snapshot revokedBob = replaceAccount(sample(),
                new AccountRow(BOB, "INACTIVE", BOB_EMAIL, 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "REVOKED"));

        MemoryTarget empty = new MemoryTarget();
        RunResult rejected = runner(revokedBob, empty, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(rejected, BOB)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(rejected, BOB)).containsExactly("REVOCATION_UNMAPPED");
        assertThat(empty.store.keySet().stream().noneMatch(k -> k.contains(BOB.toString()))).isTrue();
        assertThat(empty.store.values().stream().noneMatch(i -> "REVOKED".equals(i.attribute("devAiAccess")))).isTrue();

        MemoryTarget granted = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        runner(sample(), granted, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int writes = granted.writeCalls;
        RunResult blocked = runner(revokedBob, granted, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(blocked, BOB)).isEqualTo(Outcome.BLOCKED);
        assertThat(granted.writeCalls).isEqualTo(writes);
        assertThat(granted.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow().attribute("devAiAccess"))
                .isEqualTo("GRANTED");
    }

    @Test
    void t3r_revokedSourceBlockedBeforeConversionIssuesAreRejected() {
        // 세 조합: 미지 외부 계정, WITHDRAWN 상태, 자격 증명 누락. 대상은 GRANTED다. 모두 REJECTED가 아니라 BLOCKED여야 한다.
        Snapshot base = sample();
        AccountRow revokedAnn = new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, "REVOKED");
        Snapshot unknownExternal = withAccounts(
                replaceAccount(base, revokedAnn).accounts(), base.credentials(),
                List.of(new ExternalRow(ANN, "kakao", ANN_SUBJECT, 1L)));
        Snapshot withdrawn = replaceAccount(base,
                new AccountRow(ANN, "WITHDRAWN", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, "REVOKED"));
        Snapshot missingCredential = withAccounts(
                replaceAccount(base, revokedAnn).accounts(),
                base.credentials().stream().filter(c -> !c.accountId().equals(ANN)).toList(),
                base.externals());

        Map<Snapshot, String> cases = new LinkedHashMap<>();
        cases.put(unknownExternal, "UNKNOWN_ENUM");
        cases.put(withdrawn, "UNKNOWN_ENUM");
        cases.put(missingCredential, "MISSING_VALUE");
        for (Map.Entry<Snapshot, String> c : cases.entrySet()) {
            MemoryTarget target = new MemoryTarget();
            target.store.put(key(new MigratedItem(Table.ACCOUNT_STATUS, ANN.toString(), null,
                    Map.of("devAiAccess", "GRANTED"))), new MigratedItem(Table.ACCOUNT_STATUS, ANN.toString(), null,
                    Map.of("devAiAccess", "GRANTED")));
            RunResult result = runner(c.getKey(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

            assertThat(outcomeOf(result, ANN)).isEqualTo(Outcome.BLOCKED);
            assertThat(reasonsOf(result, ANN)).contains("SOURCE_ONLY_REVOKED", c.getValue());
            assertThat(target.get(Table.IDENTITY, "ACCT#" + ANN, "PROFILE")).isEmpty();
            assertThat(target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow().attribute("devAiAccess"))
                    .isEqualTo("GRANTED");
        }
    }

    @Test
    void t8_resumeAfterMidBatchWriteFailureMatchesCleanRun() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;

        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.store.keySet().stream().noneMatch(k -> k.contains(BOB.toString()))).isTrue();
        assertThat(checkpoint.saved.lastAccountId()).isEqualTo(ANN.toString());
        assertThat(checkpoint.saved.processed()).isEqualTo(1L);
        assertThat(checkpoint.saved.counts()).containsEntry("WRITTEN", 1L);

        target.failWriteAt = -1;
        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(resumed.report().resumed()).isTrue();
        assertThat(resumed.report().readFromStart()).isFalse();
        assertThat(resumed.report().processedThisRun()).isEqualTo(2L);
        assertThat(resumed.report().cumulative(Outcome.WRITTEN)).isEqualTo(3L);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t8_blockedAndRejectedAccountsSurviveInterruptionAndResume() {
        // 처음부터(빈 대상) 시작한다. 폐기된 원천 계정은 쓸 항목이 없이 REJECTED가 된다(REVOCATION_UNMAPPED).
        Snapshot source = replaceAccount(sample(),
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, "REVOKED"));
        // 기준: 중단 없이 한 번에 끝낸 실행의 누적 결과. 중단 뒤 이어 한 결과가 여기와 같아야 한다.
        RunResult clean = runner(source, new MemoryTarget(), new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(clean.report().cumulative(Outcome.REJECTED) + clean.report().cumulative(Outcome.BLOCKED))
                .isGreaterThan(0L);

        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.counts()).containsEntry("REJECTED", clean.report().cumulative(Outcome.REJECTED));

        target.failWriteAt = -1;
        RunResult resumed = runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(resumed.report().resumed()).isTrue();
        for (Outcome outcome : List.of(Outcome.BLOCKED, Outcome.REJECTED, Outcome.WRITTEN)) {
            assertThat(resumed.report().cumulative(outcome)).isEqualTo(clean.report().cumulative(outcome));
        }
        assertThat(resumed.report().complete()).isEqualTo(clean.report().complete());
    }

    @Test
    void t8_seededAccountOverlapIsRefusedBeforeWrite() {
        Snapshot source = sample();
        Snapshot revokedAnn = replaceAccount(source,
                new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS, 1_700_000_100_000_000L, 0L, "REVOKED"));
        MemoryTarget target = new MemoryTarget();
        seedAccount(target, cleanRunStore(source), ANN);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 1;

        // 준비된 계정 행(표식 없음)이 원천 키와 겹치므로 적재 전 점검이 쓰기 전에 멈춘다(설계 4.2 1번).
        assertThatThrownBy(() -> runner(revokedAnn, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class).hasMessageContaining("IDENTITY_KEY_OVERLAP");
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void t8_checkpointSaveFailureAfterWriteLeadsToSameResult() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        // 1번 저장은 쓰기 전 실행 ID 저장이다. 2번 저장(첫 계정 뒤)을 실패시켜 계정 쓰기 뒤의 저장 실패를 본다.
        checkpoint.failSaveAt = 2;

        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class)
                .hasMessage("체크포인트 저장 실패(IllegalStateException)")
                .hasMessageNotContaining(ANN_EMAIL);
        assertThat(checkpoint.saved.lastAccountId()).isEmpty();
        assertThat(checkpoint.saved.runIds()).hasSize(1);
        assertThat(target.store).isNotEmpty();

        checkpoint.failSaveAt = -1;
        int writesBeforeRerun = target.writeCalls;
        RunResult rerun = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(outcomeOf(rerun, ANN)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(target.writeCalls - writesBeforeRerun).isEqualTo(2);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t8_writeSucceededButResponseLostIsRecheckedOnResume() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failAfterWriteAt = 1;

        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("쓰기 결과를 확인하지 못했다");
        assertThat(target.get(Table.IDENTITY, "ACCT#" + ANN, "PROFILE")).isPresent();
        // 쓰기 전 저장된 체크포인트는 실행 ID만 가진다. 계정 진행은 아직 없다.
        assertThat(checkpoint.saved.lastAccountId()).isEmpty();
        assertThat(checkpoint.saved.runIds()).hasSize(1);

        target.failAfterWriteAt = -1;
        RunResult rerun = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(rerun, ANN)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t8_pageSizesOneAndTwoGiveSameResult() {
        Snapshot source = sample();
        for (int size : List.of(1, 2)) {
            MemoryTarget target = new MemoryTarget();
            MemoryCheckpoint checkpoint = new MemoryCheckpoint();
            RunResult result = new IdentityTransferRunner(KEYER, new MemorySource(source), target, checkpoint)
                    .run(new Options(true, VERSION, size, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
            assertThat(result.report().processedThisRun()).isEqualTo(3L);
            assertThat(result.report().cumulative(Outcome.WRITTEN)).isEqualTo(3L);
            assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
        }
    }

    @Test
    void t8_orphanRowInPageStopsRun() {
        Source orphan = new Source() {
            @Override
            public String sourceIdentity() {
                return "orphan-source";
            }

            @Override
            public Snapshot readPage(String after, int limit) {
                return after.isEmpty()
                        ? new Snapshot(List.of(sample().accounts().get(0)),
                                List.of(new CredentialRow(UUID.fromString("77777777-7777-4777-8777-777777777777"), "x", "y", 0L)),
                                List.of())
                        : new Snapshot(List.of(), List.of(), List.of());
            }
        };
        MemoryTarget target = new MemoryTarget();

        assertThatThrownBy(() -> new IdentityTransferRunner(KEYER, orphan, target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("소속 계정이 없는 행");
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void t8_checkpointFromAnotherToolVersionRefusesResume() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(ANN.toString(), 1L, "identity-transfer-runner/0", Map.of("WRITTEN", 1L));

        assertThatThrownBy(() -> runner(sample(), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void readFailuresAreWrappedWithoutPersonalValues() {
        MemorySource failingSource = new MemorySource(sample());
        failingSource.failRead = true;
        assertThatThrownBy(() -> new IdentityTransferRunner(KEYER, failingSource, new MemoryTarget(), new MemoryCheckpoint())
                .run(Options.dryRun(VERSION)))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("source down");

        MemoryTarget failingGet = new MemoryTarget();
        failingGet.failGet = true;
        assertThatThrownBy(() -> runner(sample(), failingGet, new MemoryCheckpoint()).run(Options.dryRun(VERSION)))
                .isInstanceOf(TransferException.class)
                .hasMessage("대상 읽기 실패(IllegalStateException)")
                .hasMessageNotContaining("9@example.test");

        MemoryCheckpoint failingLoad = new MemoryCheckpoint();
        failingLoad.failLoad = true;
        assertThatThrownBy(() -> runner(sample(), new MemoryTarget(), failingLoad).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class)
                .hasMessage("체크포인트 읽기 실패(IllegalStateException)");

        MemoryTarget failingQuery = new MemoryTarget();
        failingQuery.failQuery = true;
        RunResult written = runner(sample(), failingQuery, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThatThrownBy(() -> runner(sample(), failingQuery, new MemoryCheckpoint())
                .rollback(written.createdItems(), true))
                .isInstanceOf(TransferException.class)
                .hasMessage("되돌리기 조회 실패(IllegalStateException)");
    }

    @Test
    void t10_countRuleHoldsAfterWrite() {
        MemoryTarget target = new MemoryTarget();
        RunResult result = runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        long identity = target.store.values().stream().filter(i -> i.table() == Table.IDENTITY).count();
        long status = target.store.values().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS).count();
        assertThat(identity).isEqualTo(4L * 3 + 2L * 1);
        assertThat(status).isEqualTo(3L);
        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
    }

    @Test
    void t9_reportsCheckpointsAndErrorsDoNotLeakPersonalValues() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        List<String> outputs = new ArrayList<>();
        try {
            runner(sample(), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        } catch (TransferException e) {
            outputs.add(e.getMessage());
        }
        target.failWriteAt = -1;
        RunResult result = runner(sample(), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        outputs.add(result.report().toString());
        outputs.add(result.createdItems().toString());
        outputs.add(String.valueOf(checkpoint.saved));
        outputs.add(new RollbackReport(false, 1, 7, 0, 0, false, 0, 0).toString());

        String all = String.join("\n", outputs);
        for (String forbidden : List.of(ANN_EMAIL, "bob@example.test", CAROL_EMAIL, ANN_HASH, ANN_LOGIN,
                "bob-login", "carol-login", ANN_SUBJECT, "SYNTHETIC-HASH")) {
            assertThat(all).doesNotContain(forbidden);
        }
    }

    @Test
    void t11_rollbackDeletesOnlyFullyUnchangedAccountGroups() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult run = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(key(bobStatus), bobStatus.with("version", 5L));
        MigratedItem carolStatus = target.get(Table.ACCOUNT_STATUS, CAROL.toString(), null).orElseThrow();
        target.store.put(key(carolStatus), carolStatus.with("revokedAfter", 1_700_000_400L));

        IdentityTransferRunner r = runner(source, target, checkpoint);
        RollbackReport dry = r.rollback(run.createdItems(), false);
        assertThat(dry.accountsTargeted()).isEqualTo(1);
        assertThat(dry.itemsTargeted()).isEqualTo(7);
        assertThat(dry.accountsSkippedChanged()).isEqualTo(1);
        assertThat(dry.accountsSkippedRevocationMarked()).isEqualTo(1);
        assertThat(dry.checkpointCleared()).isFalse();
        assertThat(target.deleteCalls).isZero();

        RollbackReport applied = r.rollback(run.createdItems(), true);
        assertThat(applied.accountsTargeted()).isEqualTo(1);
        assertThat(applied.itemsTargeted()).isEqualTo(7);
        assertThat(applied.checkpointCleared()).isFalse();
        // 완료가 아니므로 실행 id는 남기고 위치만 처음으로 되돌린다(계약 3.2a, PR 215 MAJOR-2·MINOR-4).
        assertThat(checkpoint.saved.runIds()).containsExactly(run.report().runId());
        assertThat(checkpoint.saved.lastAccountId()).isEmpty();
        // ANN 전체(실행 기록 포함 8개)만 지워지고, 변경되거나 회수 표식이 있는 BOB·CAROL 계정은 하나도 지워지지 않는다.
        assertThat(target.store.values()).hasSize(10);
        assertThat(target.store.values()).contains(bobStatus.with("version", 5L), carolStatus.with("revokedAfter", 1_700_000_400L));
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, BOB.toString()))).hasSize(5);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, CAROL.toString()))).hasSize(5);
    }

    @Test
    void t11_changedCredentialKeepsWholeAccountGroup() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem cred = target.get(Table.IDENTITY, "ACCT#" + ANN, "CRED#PASSWORD").orElseThrow();
        target.store.put(key(cred), cred.with("passwordHash", "$2a$CHANGED-AT-RUNTIME"));

        RollbackReport applied = runner(source, target, new MemoryCheckpoint()).rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
    }

    @Test
    void t11_extraExternalOrPendingMarkerKeepsWholeAccountGroup() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        target.store.put("IDENTITY|EXT#google#extra-sub|OWNER", new MigratedItem(Table.IDENTITY, "EXT#google#extra-sub", "OWNER",
                Map.of("accountId", ANN.toString(), "createdAt", 1L, "createdAtMicros", 1L)));
        target.store.put("IDENTITY|REVOKE_PENDING#" + BOB + "|PENDING", new MigratedItem(Table.IDENTITY,
                "REVOKE_PENDING#" + BOB, "PENDING", Map.of("accountId", BOB.toString())));

        RollbackReport applied = runner(source, target, new MemoryCheckpoint()).rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsSkippedRevocationMarked()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(1);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(8);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, BOB.toString()))).hasSize(6);
    }

    @Test
    void t11_rollbackThenRerunWritesAgainAndIsNotFalseSuccess() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        IdentityTransferRunner r = runner(source, target, checkpoint);
        RunResult first = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        RollbackReport applied = r.rollback(first.createdItems(), true);
        assertThat(applied.accountsTargeted()).isEqualTo(3);
        assertThat(applied.itemsTargeted()).isEqualTo(17);
        assertThat(target.store).isEmpty();

        RunResult again = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(again.report().count(Outcome.WRITTEN)).isEqualTo(3);
        assertThat(again.report().cumulative(Outcome.WRITTEN)).isEqualTo(3L);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t11_scanFailureBeforeAnyDeleteThenWriteRestoresAccounts() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult first = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        // NOTE 3: 끝까지 읽은 쓰기 실행이 남긴 체크포인트를 둔 상태에서 스캔이 실패하면 같은 객체가 그대로여야 한다.
        assertThat(checkpoint.saved).isNotNull();
        assertThat(checkpoint.saved.runIds()).contains(first.report().runId());
        Checkpoint beforeCp = checkpoint.saved;
        target.failScanAt = 1; // 되돌리기는 계정 묶음을 한 번 읽는다. 그 읽기가 실패하면 아무것도 지우지 않는다.

        assertThatThrownBy(() -> runner(source, target, checkpoint).rollback(first.createdItems(), true))
                .isInstanceOf(TransferException.class);
        assertThat(target.store).isEqualTo(before);
        assertThat(target.deleteCalls).isZero();
        // 스캔이 실패하면 체크포인트를 건드리지 않는다(위치 초기화는 스캔 뒤에 한다).
        assertThat(checkpoint.saved).isSameAs(beforeCp);

        target.failScanAt = -1;
        RunResult again = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(again.report().readFromStart()).isTrue();
        assertThat(again.report().processedThisRun()).isEqualTo(3L);
        assertThat(outcomeOf(again, ANN)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(outcomeOf(again, BOB)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(outcomeOf(again, CAROL)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t11_deleteFailureMidRollbackThenWriteStartsFromBeginningAndRestoresDeletedAccount() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult first = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        target.failDeleteAt = 2; // 두 번째 계정(BOB) 삭제에서 실패한다. 첫 계정(ANN)은 이미 지워졌다.

        assertThatThrownBy(() -> runner(source, target, checkpoint).rollback(first.createdItems(), true))
                .isInstanceOf(TransferException.class);
        assertThat(target.store.keySet().stream().noneMatch(k -> k.contains(ANN.toString()))).isTrue();

        target.failDeleteAt = -1;
        RunResult again = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(again, ANN)).isEqualTo(Outcome.WRITTEN);
        assertThat(outcomeOf(again, BOB)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(withoutRunMarkers(target.store)).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t11_checkpointPositionResetFailureStopsBeforeAnyDelete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult first = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(first.report().runId()));
        checkpoint.failSaveAt = checkpoint.saveCalls + 1;

        assertThatThrownBy(() -> runner(source, target, checkpoint).rollback(first.createdItems(), true))
                .isInstanceOf(TransferException.class)
                .hasMessage("체크포인트 위치 초기화 실패(IllegalStateException)");
        assertThat(target.deleteCalls).isZero();
        assertThat(target.store).isEqualTo(before);
    }

    @Test
    void rr1_everyCreatedAccountCarriesRunMarkerOnItsStatusItemAndNoSeparateRecord() {
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        List<MigratedItem> statuses = run.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS).toList();
        assertThat(statuses).hasSize(3);
        String runId = String.valueOf(statuses.get(0).attribute("xferRunId"));
        for (MigratedItem status : statuses) {
            assertThat(status.attribute("xferRunId")).isEqualTo(runId);
            assertThat(status.attribute("xferWrittenVersion")).isEqualTo(status.attribute("version"));
            assertThat(target.store).containsKey(key(status));
        }
        // 별도 실행 기록 항목은 만들지 않는다(묶음 크기가 늘지 않는다).
        assertThat(target.store.values().stream().filter(i -> i.pk().startsWith("XFER#"))).isEmpty();
        assertThat(target.store).hasSize(17);
        assertThat(statuses.toString()).doesNotContain(ANN_EMAIL);
    }

    @Test
    void rr2_failedRunRecordWriteLeavesNoPartialGroupAndNoSuccess() {
        MemoryTarget target = new MemoryTarget();
        target.failWriteAt = 1;
        assertThatThrownBy(() -> runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.store).isEmpty();
    }

    @Test
    void rr3_rollbackSkipsAccountWhoseValueChangedAfterTheCheck() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        IdentityTransferRunner r = runner(source, target, new MemoryCheckpoint());
        RunResult run = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem annStatus = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        // 조회 직후, 삭제 직전에 런타임이 ANN 상태를 바꾼다.
        target.afterQuery = id -> {
            if (id.equals(ANN.toString())) {
                target.store.put(key(annStatus), annStatus.with("version", 7L));
            }
        };

        RollbackReport applied = r.rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values()).contains(annStatus.with("version", 7L));
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
    }

    @Test
    void rr4_rollbackNeverDeletesAccountWhoseRunMarkerNamesAnotherRun() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        IdentityTransferRunner r = runner(source, target, new MemoryCheckpoint());
        RunResult run = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem annStatus = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        // ANN의 실행 표식을 다른 실행 것으로 바꾼다(다른 실행이 만든 계정이라는 뜻).
        target.store.put(key(annStatus), annStatus.with("xferRunId", "other-run"));

        RollbackReport applied = r.rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
    }

    @Test
    void rr8_groupLimitIsolatesOnlyTheAccountOverTheLimit() {
        Snapshot source = sample();
        RunResult clean = runner(source, new MemoryTarget(), new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int annSize = (int) clean.createdItems().stream()
                .filter(i -> IdentityTransferRunner.accountOf(i).equals(ANN.toString())).count();
        assertThat(IdentityTransferRunner.DEFAULT_MAX_GROUP_ITEMS).isEqualTo(100);

        // 경계: 묶음 항목 수가 상한과 같으면 쓴다.
        MemoryTarget atLimit = new MemoryTarget();
        RunResult ok = new IdentityTransferRunner(KEYER, new MemorySource(source), atLimit, new MemoryCheckpoint(), annSize)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(ok, ANN)).isEqualTo(Outcome.WRITTEN);

        // 상한을 한 칸 넘으면 그 계정만 격리하고 한 항목도 쓰지 않는다.
        MemoryTarget over = new MemoryTarget();
        RunResult limited = new IdentityTransferRunner(KEYER, new MemorySource(source), over, new MemoryCheckpoint(), annSize - 1)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(limited, ANN)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(limited, ANN)).containsExactly("GROUP_TOO_LARGE");
        assertThat(over.store.values().stream().noneMatch(i -> MemoryTarget.owns(i, ANN.toString()))).isTrue();
    }

    @Test
    void rr10_financeEntitlementItemCountsTowardTheGroupLimitAtTheBoundary() {
        Snapshot base = sample();
        List<IdentityMigrationModel.ExternalRow> rows = new java.util.ArrayList<>(base.externals());
        rows.add(new IdentityMigrationModel.ExternalRow(ANN, IdentityFinanceEntitlement.PROVIDER, ANN.toString(), 1_700_000_300_500_000L));
        Snapshot source = new Snapshot(base.accounts(), base.credentials(), rows);
        IdentityFinanceEntitlement.RevocationSource complete = () -> IdentityFinanceEntitlement.RevocationList.complete(java.util.Map.of());

        RunResult clean = new IdentityTransferRunner(KEYER, new MemorySource(source), new MemoryTarget(), new MemoryCheckpoint(),
                IdentityTransferRunner.DEFAULT_MAX_GROUP_ITEMS, complete)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int annSize = (int) clean.createdItems().stream()
                .filter(i -> IdentityTransferRunner.accountOf(i).equals(ANN.toString())).count();
        assertThat(clean.createdItems()).anyMatch(i -> ENT_SK_FOR_TEST.equals(i.sk()) && IdentityTransferRunner.accountOf(i).equals(ANN.toString()));

        // 자격 항목이 묶음 항목 수에 들어간다. 상한이 같으면 쓰고, 한 칸 작으면 그 계정만 GROUP_TOO_LARGE로 격리한다.
        MemoryTarget atLimit = new MemoryTarget();
        RunResult ok = new IdentityTransferRunner(KEYER, new MemorySource(source), atLimit, new MemoryCheckpoint(), annSize, complete)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(ok, ANN)).isEqualTo(Outcome.WRITTEN);

        MemoryTarget over = new MemoryTarget();
        RunResult limited = new IdentityTransferRunner(KEYER, new MemorySource(source), over, new MemoryCheckpoint(), annSize - 1, complete)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(limited, ANN)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(limited, ANN)).containsExactly("GROUP_TOO_LARGE");
        assertThat(over.store.values().stream().noneMatch(i -> MemoryTarget.owns(i, ANN.toString()))).isTrue();
    }

    private static final String ENT_SK_FOR_TEST = "ENT#FINANCE_HARNESS";

    @Test
    void rr9_accountWithoutMarkerIsSkippedNotDeleted() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        IdentityTransferRunner r = runner(source, target, new MemoryCheckpoint());
        RunResult run = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem annStatus = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        // 표식이 없는 계정(방어선 시험). 실제 런타임 변경은 UpdateItem이라 표식을 남기고 version을 올린다. 되돌리기는 이 계정을 건너뛴다.
        target.store.put(key(annStatus), withoutRunMarkerForTest(annStatus));

        RollbackReport applied = r.rollback(run.createdItems(), true);

        assertThat(applied.accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.accountsTargeted()).isEqualTo(2);
    }

    private static MigratedItem withoutRunMarkerForTest(MigratedItem item) {
        return IdentityTransferRunner.withoutRunMarker(item);
    }

    @Test
    void rr5_rerunAfterRollbackAndRepeatedRollbackAreSafe() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        IdentityTransferRunner r = runner(source, target, checkpoint);
        RunResult first = r.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> afterFirst = new LinkedHashMap<>(target.store);

        // 같은 입력으로 다시 실행하면 새 기록을 만들지 않고 이미 같음으로 센다.
        RunResult rerun = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(rerun.report().count(Outcome.ALREADY_LOADED)).isEqualTo(3);
        assertThat(rerun.createdItems()).isEmpty();
        assertThat(target.store).isEqualTo(afterFirst);

        RollbackReport once = r.rollback(first.createdItems(), true);
        assertThat(once.accountsTargeted()).isEqualTo(3);
        RollbackReport twice = r.rollback(first.createdItems(), true);
        assertThat(twice.accountsTargeted()).isZero();
        assertThat(twice.accountsAlreadyAbsent()).isEqualTo(3);
        assertThat(target.store).isEmpty();
    }

    @Test
    void rr6_recheckFindsAccountOnlyInTargetWithoutDeletingIt() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(new IdentityFullRecheck(KEYER, new MemorySource(source), target).run(100).complete()).isTrue();

        UUID extra = UUID.fromString("77777777-7777-4777-8777-777777777777");
        MigratedItem extraStatus = new MigratedItem(Table.ACCOUNT_STATUS, extra.toString(), null,
                Map.of("accountStatus", "ACTIVE", "version", 0L, "updatedAt", 1L, "updatedAtMicros", 1L,
                        "devAiAccess", "GRANTED"));
        target.store.put(key(extraStatus), extraStatus);
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);

        IdentityFullRecheck.RecheckReport report = new IdentityFullRecheck(KEYER, new MemorySource(source), target).run(100);

        assertThat(report.findings()).containsEntry("TARGET_ONLY_ACCOUNT", 1L);
        assertThat(report.complete()).isFalse();
        assertThat(target.store).isEqualTo(before);
    }

    @Test
    void rr7_recheckDoesNotReportAnythingWhenTargetListingIsInterrupted() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        target.failList = true;

        assertThatThrownBy(() -> new IdentityFullRecheck(KEYER, new MemorySource(source), target).run(100))
                .isInstanceOf(TransferException.class)
                .hasMessageNotContaining("9@example.test");
    }

    static String runIdOf(RunResult run) {
        return String.valueOf(run.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                .findFirst().orElseThrow().attribute("xferRunId"));
    }

    @Test
    void rec1_recoveryWithoutTheInMemoryListRestoresExactlyTheRunsAccounts() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = runIdOf(run);
        // 프로세스가 죽은 뒤를 흉내 낸다: 새 실행기, 빈 목록.
        IdentityTransferRunner fresh = runner(source, target, new MemoryCheckpoint());

        IdentityTransferRunner.RecoveryReport dry = fresh.rollbackRun(runId, new MemorySource(source), 1, false);
        assertThat(dry.accountsWithMarker()).isEqualTo(3);
        assertThat(dry.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(target.store).hasSize(17);

        IdentityTransferRunner.RecoveryReport applied = fresh.rollbackRun(runId, new MemorySource(source), 1, true);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(applied.rollback().itemsTargeted()).isEqualTo(17);
        assertThat(target.store).isEmpty();
    }

    @Test
    void rec2_otherRunAndChangedAccountAreNotDeletedByRecovery() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = runIdOf(run);
        MigratedItem carolStatus = target.get(Table.ACCOUNT_STATUS, CAROL.toString(), null).orElseThrow();
        target.store.put(key(carolStatus), carolStatus.with("xferRunId", "other-run"));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(key(bobStatus), bobStatus.with("version", 5L));

        IdentityTransferRunner.RecoveryReport applied = runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);

        // 표식은 PROFILE에도 붙으므로 CAROL(PROFILE 표식은 이 실행, 상태 행 표식은 다른 실행)도 표식 계정이다.
        // 상태 행이 다른 실행 표식이라 건너뛴다. 그래서 완료가 아니다(RPL-565 G-9).
        assertThat(applied.accountsWithMarker()).isEqualTo(3);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(1);
        assertThat(applied.rollback().accountsSkippedChanged()).isEqualTo(2);
        assertThat(applied.fullyRolledBack()).isFalse();
        assertThat(target.store.values()).contains(bobStatus.with("version", 5L), carolStatus.with("xferRunId", "other-run"));
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, CAROL.toString()))).hasSize(5);
    }

    @Test
    void rec3_blankRunIdIsRefusedBeforeAnyRead() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        for (String blank : Arrays.asList(null, "", "   ")) {
            assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                    .rollbackRun(blank, new MemorySource(source), 2, true))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(target.store).isEqualTo(before);
        assertThat(target.deleteCalls).isZero();
    }

    @Test
    void rec4_noMarkedAccountIsAnErrorNotAZeroSuccess() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .rollbackRun("no-such-run", new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("대상 0건");
        assertThat(target.store).isEqualTo(before);
    }

    @Test
    void rec5_firstScanInterruptionStopsRecoveryWithoutDeleting() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        target.failScanAt = 1; // 되돌리기 전 묶음 읽기가 끊기면 아무것도 지우지 않는다.
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class)
                .hasMessageNotContaining("9@example.test");
        assertThat(target.store).isEqualTo(before);
        assertThat(target.deleteCalls).isZero();
    }

    @Test
    void rec6_postApplyScanFailureAfterDeletesStopsAndIsNotComplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        target.failScanAt = 2; // 1차는 묶음 읽기, 2차는 삭제 뒤 확인 스캔이다.
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("완료로 보고하지 않는다");
        assertThat(target.deleteCalls).isPositive();
    }

    @Test
    void rec7_sourceReadFailureStopsRecoveryWithoutDeleting() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        MemorySource failing = new MemorySource(source);
        failing.failRead = true;
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint()).rollbackRun(runId, failing, 2, true))
                .isInstanceOf(TransferException.class)
                .hasMessage("원천 읽기 실패(IllegalStateException)");
        assertThat(target.store).isEqualTo(before);
    }

    @Test
    void rec8_markedAccountMissingFromSourceIsKeptAndReported() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        Snapshot withoutCarol = withAccounts(
                source.accounts().stream().filter(a -> !a.id().equals(CAROL)).toList(),
                source.credentials().stream().filter(c -> !c.accountId().equals(CAROL)).toList(),
                source.externals());

        IdentityTransferRunner.RecoveryReport applied = runner(withoutCarol, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(withoutCarol), 2, true);

        assertThat(applied.accountsWithMarker()).isEqualTo(3);
        assertThat(applied.accountsNotInSource()).isEqualTo(1);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, CAROL.toString()))).hasSize(5);
    }

    @Test
    void dy1_versionRaisedOnBothSidesIsKeptBecauseTheRecordedValueDiffers() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = runIdOf(run);
        // 원천과 대상에 같은 새 version을 함께 올린다. 기록된 쓴 버전과 달라서 되돌리기는 이 계정을 지우지 않는다.
        MigratedItem annStatus = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        target.store.put(key(annStatus), annStatus.with("version", 9L));
        Snapshot raised = replaceAccount(source, new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS,
                1_700_000_100_000_000L, 9L, null));

        IdentityTransferRunner.RecoveryReport applied = runner(raised, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(raised), 2, true);

        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(applied.rollback().accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.fullyRolledBack()).isFalse();
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
    }

    @Test
    void dy2_sourceChangedAfterMigrationKeepsTheAccount() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        // 이관 뒤 원천만 바뀌었다(대상은 그대로). 다시 만든 기대 값과 현재 값이 달라 건너뛴다.
        Snapshot changedSource = replaceAccount(source, new AccountRow(ANN, "ACTIVE", ANN_EMAIL, ANN_CREATED_MICROS,
                1_700_000_100_000_000L, 9L, null));

        IdentityTransferRunner.RecoveryReport applied = runner(changedSource, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(changedSource), 2, true);

        assertThat(applied.rollback().accountsSkippedChanged()).isEqualTo(1);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
        assertThat(applied.fullyRolledBack()).isFalse();
    }

    @Test
    void dy3_markedAccountThatCannotBeRebuiltFromSourceIsKeptAndCounted() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        // 원천의 ANN 로그인 ID가 비었다. 값으로 다시 만들 수 없으므로 지우지 않는다.
        Snapshot broken = new Snapshot(source.accounts(),
                source.credentials().stream().map(c -> c.accountId().equals(ANN)
                        ? new CredentialRow(ANN, " ", c.passwordHash(), c.credentialRevision()) : c).toList(),
                source.externals());

        IdentityTransferRunner.RecoveryReport applied = runner(broken, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(broken), 2, true);

        assertThat(applied.accountsUnverifiable()).isEqualTo(1);
        assertThat(applied.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(target.store.values().stream().filter(i -> MemoryTarget.owns(i, ANN.toString()))).hasSize(7);
        assertThat(applied.fullyRolledBack()).isFalse();
    }

    @Test
    void dy4_dryRunDeletesNothingKeepsTheCheckpointAndIsNeverFullyRolledBack() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        Map<String, MigratedItem> before = new LinkedHashMap<>(target.store);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        Checkpoint saved = new Checkpoint("zzz", 4L, VERSION, Map.of("WRITTEN", 3L));
        checkpoint.saved = saved;

        IdentityTransferRunner.RecoveryReport dry = runner(source, target, checkpoint)
                .rollbackRun(runId, new MemorySource(source), 2, false);

        assertThat(dry.rollback().applied()).isFalse();
        assertThat(dry.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(dry.fullyRolledBack()).isFalse();
        assertThat(target.deleteCalls).isZero();
        assertThat(target.store).isEqualTo(before);
        assertThat(checkpoint.clearCalls).isZero();
        assertThat(checkpoint.saved).isSameAs(saved);
    }

    @Test
    void dy5_partialDeleteThenFailureThenRerunFinishesTheRollback() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        target.failDeleteAt = 2; // ANN은 지워지고 BOB 삭제에서 실패한다.
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class);
        assertThat(target.store.values().stream().noneMatch(i -> MemoryTarget.owns(i, ANN.toString()))).isTrue();

        target.failDeleteAt = -1;
        IdentityTransferRunner.RecoveryReport again = runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);

        // 다시 실행은 아직 표식이 남은 두 계정(BOB, CAROL)만 본다. 지운 수와 이미 없는 수의 합이 표식 계정 수와 같다.
        assertThat(again.accountsWithMarker()).isEqualTo(2);
        assertThat(again.rollback().accountsTargeted()).isEqualTo(2);
        assertThat(again.fullyRolledBack()).isTrue();
        assertThat(target.store).isEmpty();
    }

    @Test
    void dy6_runIdIsAnnouncedBeforeTheFirstWriteAndMatchesTheReport() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        target.failWriteAt = 1;
        List<String> announced = new ArrayList<>();
        assertThatThrownBy(() -> new IdentityTransferRunner(KEYER, new MemorySource(source), target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()), announced::add))
                .isInstanceOf(TransferException.class);
        // 쓰기 실패 전에 실행 id가 이미 알려졌다. 호출자는 죽은 뒤에도 이 id로 표식을 찾을 수 있다.
        assertThat(announced).hasSize(1);
        assertThat(target.store).isEmpty();

        target.failWriteAt = -1;
        List<String> second = new ArrayList<>();
        RunResult run = new IdentityTransferRunner(KEYER, new MemorySource(source), target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()), second::add);
        assertThat(second).hasSize(1);
        assertThat(run.report().runId()).isEqualTo(second.get(0));
        assertThat(runIdOf(run)).isEqualTo(second.get(0));
    }

    @Test
    void dy7_fullRecoveryIsReportedAsFullyRolledBackOnlyWhenAppliedAndCountsMatch() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        IdentityTransferRunner.RecoveryReport applied = runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);
        assertThat(applied.accountsWithMarker()).isEqualTo(3);
        assertThat(applied.fullyRolledBack()).isTrue();
        assertThat(target.store).isEmpty();
    }

    @Test
    void rejectsRevocationWhenConverterOutputHasNoRevocationFields() {
        assertThat(IdentityTransferRunner.revocationComplete(List.of(
                new MigratedItem(Table.ACCOUNT_STATUS, ANN.toString(), null, Map.of("devAiAccess", "REVOKED")))))
                .isFalse();
    }

    private static Map<String, Object> accountCreatedMicros(MemoryTarget target) {
        IdentityReverseItemConverter.ReverseResult back = new IdentityReverseItemConverter()
                .reverse(List.copyOf(target.store.values()));
        return back.snapshot().accounts().stream()
                .collect(Collectors.toMap(a -> a.id().toString(), a -> (Object) a.createdAtMicros()));
    }

    private static Outcome outcomeOf(RunResult result, UUID id) {
        return result.report().results().stream().filter(r -> r.accountId().equals(id)).findFirst()
                .orElseThrow().outcome();
    }

    private static List<String> reasonsOf(RunResult result, UUID id) {
        return result.report().results().stream().filter(r -> r.accountId().equals(id)).findFirst()
                .orElseThrow().reasons();
    }

    static String key(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
    }

    /** 원천 총수를 알 수 없는 원천. 실행기는 총수가 없으면 완료로 보지 않는다. */
    static final class UnknownTotals implements Source {
        private final Source delegate;

        UnknownTotals(Snapshot all) {
            this.delegate = new MemorySource(all);
        }

        @Override
        public String sourceIdentity() {
            return delegate.sourceIdentity();
        }

        @Override
        public Snapshot readPage(String afterAccountId, int limit) {
            return delegate.readPage(afterAccountId, limit);
        }

        @Override
        public Optional<SourceTotals> declaredTotals() {
            return Optional.empty();
        }
    }

    private static IdentityTransferRunner runnerOver(Source source, MemoryTarget target, MemoryCheckpoint checkpoint) {
        return new IdentityTransferRunner(KEYER, source, target, checkpoint);
    }

    /** 되돌리기 점검에 넣을 첫 실행 목록. 저장소 판정이 거절하면 빈 목록을 넣고, 되돌리기는 그 사유로 거절된다. 목록 불일치 거절은 전용 시험이 본다. */
    private static List<MigratedItem> storedCopies(List<String> ids) {
        RunStore.FirstRunLookup lookup = new MemoryCheckpoint().lookupFirstRun(ids);
        return lookup.refusal() == null ? lookup.copies() : List.of();
    }

    private static IdentityTransferRunner.WholeRollbackReport wholeRollback(IdentityTransferRunner runner,
                                                                           List<String> ids,
                                                                           IdentityTransferRunner.PreloadCheck preload,
                                                                           Snapshot source, boolean apply) {
        return runner.rollbackAllRuns(ids, preload, new MemorySource(source), 2, apply, true);
    }

    /** 테스트용 첫 실행 목록. 되돌리기는 점검 보고서를 보지 않으므로 빈 보고서를 쓴다. 실제 점검 결과는 preloadCheck로 받는다. */
    private static IdentityTransferRunner.PreloadCheck firstRunCheck(List<MigratedItem> copies) {
        return new IdentityTransferRunner.PreloadCheck(new IdentityTransferRunner.PreloadCheckReport(
                false, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
    }

    /** 원천 총수를 호출 순서대로 돌려준다(마지막 값은 반복). 적재 전 점검의 두 번 읽기와 실행의 두 번 읽기를 따로 정한다. */
    static final class SequenceTotals implements Source {
        private final Source delegate;
        private final List<SourceTotals> totals;
        private int calls;

        SequenceTotals(Snapshot all, List<SourceTotals> totals) {
            this.delegate = new MemorySource(all);
            this.totals = List.copyOf(totals);
        }

        @Override
        public String sourceIdentity() {
            return delegate.sourceIdentity();
        }

        @Override
        public Snapshot readPage(String afterAccountId, int limit) {
            return delegate.readPage(afterAccountId, limit);
        }

        @Override
        public Optional<SourceTotals> declaredTotals() {
            int index = Math.min(calls++, totals.size() - 1);
            return Optional.of(totals.get(index));
        }
    }

    /** 원천 총수만 바꿔 보이는 래퍼. 첫 호출은 {@code start}, 이후 호출은 {@code end}를 준다(없으면 start). */
    static final class TotalsOverride implements Source {
        @Override
        public String sourceIdentity() {
            return delegate.sourceIdentity();
        }

        private final Source delegate;
        private final SourceTotals start;
        private final SourceTotals end;
        private int calls;

        TotalsOverride(Snapshot all, SourceTotals start) {
            this(all, start, start);
        }

        TotalsOverride(Snapshot all, SourceTotals start, SourceTotals end) {
            this.delegate = new MemorySource(all);
            this.start = start;
            this.end = end;
        }

        @Override
        public Snapshot readPage(String afterAccountId, int limit) {
            return delegate.readPage(afterAccountId, limit);
        }

        @Override
        public Optional<SourceTotals> declaredTotals() {
            calls++;
            return Optional.of(calls == 1 ? start : end);
        }
    }

    /** 원천 메모리 구현. 계정 UUID 문자열 순서로 읽는다. */
    static final class MemorySource implements Source {
        String identity = "memory-source";

        @Override
        public String sourceIdentity() {
            return identity;
        }

        private final Snapshot all;
        boolean failRead;

        MemorySource(Snapshot all) {
            this.all = all;
        }

        @Override
        public Optional<SourceTotals> declaredTotals() {
            return Optional.of(new SourceTotals(all.accounts().size(), all.credentials().size(), all.externals().size()));
        }

        @Override
        public Snapshot readPage(String afterAccountId, int limit) {
            if (failRead) {
                throw new IllegalStateException("source down 9@example.test");
            }
            List<AccountRow> accounts = all.accounts().stream()
                    .filter(a -> a.id().toString().compareTo(afterAccountId) > 0)
                    .sorted(Comparator.comparing(a -> a.id().toString()))
                    .limit(limit)
                    .toList();
            Set<UUID> ids = accounts.stream().map(AccountRow::id).collect(Collectors.toSet());
            return new Snapshot(accounts,
                    all.credentials().stream().filter(c -> ids.contains(c.accountId())).toList(),
                    all.externals().stream().filter(e -> ids.contains(e.accountId())).toList());
        }
    }

    static final List<String> COPY_CHECK_ATTRS = List.of("version", "accountStatus", "devAiAccess");

    /** 대상 메모리 구현. 묶음 쓰기는 전부 아니면 전무다. 계정 소속 항목 조회는 상태·ACCT#·accountId·회수 표식을 모두 본다. */
    static final class MemoryTarget implements Target {
        String identity = "memory-target";

        @Override
        public String targetIdentity() {
            return identity;
        }

        final Map<String, MigratedItem> store = new LinkedHashMap<>();
        int writeCalls;
        int deleteCalls;
        int failWriteAt = -1;
        int failAfterWriteAt = -1;
        boolean failGet;
        boolean failQuery;
        /** n번째 조회(1부터)에서 실패한다. -1이면 실패하지 않는다. */
        int failQueryAt = -1;
        int queryCalls;
        /** n번째 삭제 시도(1부터)에서 실패한다. -1이면 실패하지 않는다. */
        int failDeleteAt = -1;
        /** 삭제 성공 뒤에 실행한다(시험 훅). */
        Runnable afterDelete;

        /** 조회 직후(삭제 전) 호출된다. 조회와 삭제 사이에 값이 바뀌는 경우를 흉내 낸다. */
        java.util.function.Consumer<String> afterQuery = id -> { };
        boolean failList;
        boolean failAllItems;

        @Override
        public Set<String> listAccountIds() {
            if (failList) {
                throw new IllegalStateException("injected list failure 9@example.test");
            }
            Set<String> ids = new HashSet<>();
            for (MigratedItem item : store.values()) {
                if (item.table() == Table.ACCOUNT_STATUS) {
                    ids.add(item.pk());
                } else if (item.pk() != null && item.pk().startsWith("ACCT#")) {
                    ids.add(item.pk().substring("ACCT#".length()));
                } else if (item.pk() != null && item.pk().startsWith("REVOKE_PENDING#")) {
                    // 실제 대상과 같다: 키나 문자열 속성에 나오는 계정 UUID마다 그 계정 묶음이 생긴다.
                    ids.add(item.pk().substring("REVOKE_PENDING#".length()));
                }
                if (item.attribute("accountId") instanceof String id && !id.isBlank()) {
                    ids.add(id);
                }
            }
            return ids;
        }

        static boolean owns(MigratedItem item, String accountId) {
            return Objects.equals(item.pk(), accountId)
                    || (item.pk() != null && item.pk().startsWith("ACCT#" + accountId))
                    || accountId.equals(String.valueOf(item.attribute("accountId")))
                    || IdentityTransferRunner.isPendingFor(item, accountId);
        }

        @Override
        public Optional<MigratedItem> get(Table table, String pk, String sk) {
            if (failGet) {
                throw new IllegalStateException("injected get failure 9@example.test");
            }
            return Optional.ofNullable(store.get(table + "|" + pk + "|" + sk));
        }

        /** 조건 검사 직전에 호출된다. 비교 뒤 쓰기 전에 사본 행이 바뀌는 경우를 흉내 낸다. */
        Runnable beforeConditionalWrite = () -> { };

        @Override
        public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
            writeCalls++;
            if (writeCalls == failWriteAt) {
                throw new IllegalStateException("injected write failure");
            }
            beforeConditionalWrite.run();
            for (MigratedItem check : copyChecks) {
                MigratedItem now = store.get(key(check));
                if (now == null || !COPY_CHECK_ATTRS.stream().allMatch(a -> Objects.equals(now.attribute(a), check.attribute(a)))) {
                    throw new WriteConditionFailed("copy row changed");
                }
            }
            for (MigratedItem item : items) {
                if (store.containsKey(key(item))) {
                    throw new IllegalStateException("conditional check failed");
                }
            }
            for (MigratedItem item : items) {
                store.put(key(item), item);
            }
            if (writeCalls == failAfterWriteAt) {
                throw new IllegalStateException("response lost");
            }
        }

        @Override
        public Map<String, List<MigratedItem>> scanAccountGroups() {
            scanCalls++;
            if (failQuery || scanCalls == failScanAt) {
                throw new IllegalStateException("injected scan failure");
            }
            Map<String, List<MigratedItem>> out = new java.util.TreeMap<>();
            for (String id : listAccountIds()) {
                out.put(id, owned(id));
            }
            // 읽기 뒤, 삭제 전에 일어나는 런타임 변경을 흉내 낸다(afterQuery 훅은 읽기 뒤에 호출된다).
            out.keySet().forEach(afterQuery);
            return out;
        }

        int scanCalls;
        int failScanAt = -1;

        private List<MigratedItem> owned(String accountId) {
            return store.values().stream().filter(i -> owns(i, accountId)).toList();
        }

        @Override
        public List<MigratedItem> scanAllItems() {
            if (failAllItems) {
                throw new IllegalStateException("injected full read failure");
            }
            return List.copyOf(store.values());
        }

        @Override
        public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
            deleteCalls++;
            if (deleteCalls == failDeleteAt) {
                throw new IllegalStateException("injected delete failure");
            }
            boolean copyKept = expected.stream().anyMatch(IdentityTransferRunner::isCopyCheck);
            List<MigratedItem> ownedNow = owned(accountId);
            List<MigratedItem> cur = copyKept
                    ? ownedNow.stream().filter(i -> i.table() != Table.ACCOUNT_STATUS).toList() : ownedNow;
            List<MigratedItem> exp = copyKept
                    ? expected.stream().filter(i -> !IdentityTransferRunner.isCopyCheck(i)).toList() : expected;
            if (cur.stream().anyMatch(IdentityTransferRunner::isRevocationMarked)) {
                return false;
            }
            if (copyKept) {
                MigratedItem check = expected.stream().filter(IdentityTransferRunner::isCopyCheck).findFirst().orElseThrow();
                MigratedItem copy = store.get(key(check));
                if (copy == null || !COPY_CHECK_ATTRS.stream().allMatch(a -> Objects.equals(copy.attribute(a), check.attribute(a)))) {
                    return false;
                }
            }
            if (cur.size() != exp.size() || !new HashSet<>(cur).equals(new HashSet<>(exp))) {
                return false;
            }
            for (MigratedItem item : exp) {
                store.remove(key(item));
            }
            if (afterDelete != null) {
                afterDelete.run();
            }
            return true;
        }
    }

    // ---- RPL-565 설계 G-1·G-2 보강(검수 MINOR-1~3): 판정 사유, 되돌리기·쓰기 잠금, 끝 위치 저장 실패 뒤 재실행 ----

    @Test
    void lookupRefusalReasonsAreDistinctAndRolledSetsPassOnlyWhenExact() {
        MemoryCheckpoint s = new MemoryCheckpoint();
        s.beginRun("a", true, "a", List.of());
        s.beginRun("b", false, "a", List.of());
        s.beginRun("c", true, "c", List.of());
        s.beginRun("e", false, "e", List.of());
        assertThat(s.lookupFirstRun(List.of("a", "b")).refusal()).isNull();
        // 되돌리기 전에 [b]만 주면 거절하지 않는다. 되돌리기는 실행하고 판정은 거짓이다(설계 G-1).
        assertThat(s.lookupFirstRun(List.of("b")).refusal()).isNull();
        assertThat(s.lookupFirstRun(List.of("zz")).refusal()).isEqualTo("UNKNOWN_RUN_ID");
        assertThat(s.lookupFirstRun(List.of("a", "zz")).refusal()).isEqualTo("UNKNOWN_RUN_ID");
        assertThat(s.lookupFirstRun(List.of("b", "c")).refusal()).isEqualTo("MIXED_MIGRATIONS");
        s.beginRun("d", true, "d", List.of());
        assertThat(s.lookupFirstRun(List.of("a", "d")).refusal()).isEqualTo("TWO_FIRST_RUNS");
        assertThat(s.lookupFirstRun(List.of("e")).refusal()).isEqualTo("NO_FIRST_RUN");

        s.markRolledBack(List.of("a", "b"), Map.of());
        assertThat(s.lookupFirstRun(List.of("a", "b")).refusal()).isNull();
        assertThat(s.lookupFirstRun(List.of("a", "b")).rollbackGroup()).isEqualTo("a,b");
        assertThat(s.lookupFirstRun(List.of("a")).refusal()).isEqualTo("PARTIAL_SET");
        s.beginRun("f", false, "a", List.of());
        assertThat(s.lookupFirstRun(List.of("a", "b", "f")).refusal()).isEqualTo("MIXED_SET");
        assertThat(s.lookupFirstRun(List.of("a", "f")).refusal()).isEqualTo("MIXED_SET");
    }

    @Test
    void rollbackRerunFinishesAfterInterruptionBetweenMarkAndClearAndWriteDoesNotResumeRolledCheckpoint() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        List<String> ids = new ArrayList<>();
        runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()),
                ids::add);
        String runId = ids.get(0);

        // 되돌림 표시까지 끝나고 체크포인트 비우기 전에 멈춘다.
        checkpoint.failClear = true;
        assertThatThrownBy(() -> wholeOperator(runner(source, target, checkpoint), List.of(runId), source, true))
                .isInstanceOf(RuntimeException.class);
        assertThat(target.store).isEmpty();
        assertThat(checkpoint.saved).isNotNull();
        checkpoint.failClear = false;

        // 되돌린 실행의 체크포인트는 이어 하지 않는다. 쓰기 실행은 대상 쓰기 전에 멈춘다.
        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(RuntimeException.class).hasMessageContaining("되돌린");
        assertThat(target.store).isEmpty();

        // 같은 되돌리기를 다시 실행하면 끝까지 가고 체크포인트를 비운다. 삭제는 0건이다.
        IdentityTransferRunner.WholeRollbackReport again =
                wholeOperator(runner(source, target, checkpoint), List.of(runId), source, true);
        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
        assertThat(checkpoint.saved).isNull();
        assertThat(checkpoint.records.lockOwner).isNull();
    }

    @Test
    void rollbackRefusedWhileWriteHoldsLockAndWriteRefusedWhileRollbackHoldsLock() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        List<String> ids = new ArrayList<>();
        runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()),
                ids::add);
        int before = target.store.size();

        // 쓰기 실행이 잠금을 쥐고 있을 때 적용 되돌리기는 아무것도 지우지 않고 거절한다.
        checkpoint.acquireRunLock("run-held");
        assertThatThrownBy(() -> wholeOperator(runner(source, target, checkpoint), ids, source, true))
                .isInstanceOf(RuntimeException.class);
        assertThat(target.store).hasSize(before);
        // 점검만 하는 되돌리기는 잠금을 잡지 않는다.
        assertThat(wholeOperator(runner(source, target, checkpoint), ids, source, false).applied()).isFalse();
        checkpoint.releaseRunLock("run-held");

        // 되돌리기가 잠금을 쥐고 있을 때 쓰기 실행은 대상 쓰기 전에 멈춘다.
        checkpoint.acquireRunLock("rollback-held");
        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(RuntimeException.class);
        assertThat(target.store).hasSize(before);
        checkpoint.releaseRunLock("rollback-held");

        // 적용 되돌리기는 끝나면 잠금을 푼다.
        assertThat(wholeOperator(runner(source, target, checkpoint), ids, source, true).complete()).isTrue();
        assertThat(checkpoint.records.lockOwner).isNull();
    }

    @Test
    void rerunAfterEndPositionResetFailureReadsFromStartAndIsComplete() {
        Snapshot source = sample();
        MemoryCheckpoint probe = new MemoryCheckpoint();
        runner(source, new MemoryTarget(), probe).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        // 끝 위치 초기화 저장은 마지막 저장이다. 그 저장만 실패시킨다.
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.failSaveAt = probe.saveCalls;
        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(RuntimeException.class);
        checkpoint.failSaveAt = -1;

        // 끝 도달이 표시됐으므로 재실행은 처음부터 다시 읽고 실제로 계정을 처리한다. 0건을 완료로 읽지 않는다.
        RunResult rerun = runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(rerun.report().readFromStart()).isTrue();
        assertThat(rerun.report().processedThisRun()).isPositive();
        assertThat(rerun.report().complete()).isTrue();
    }

    static final class MemoryCheckpoint implements RunStore {
        Checkpoint saved;
        int saveCalls;
        int loadCalls;
        int failSaveAt = -1;
        boolean failLoad;
        boolean failClear;
        int clearCalls;
        static final Map<String, Records> DURABLE = new HashMap<>();

        /** 실행 기록(실행 정보, 되돌림 집합, 끝 도달, 색인, 잠금)은 대상별로 한 벌이다. 운영의 내구 저장소를 흉내 낸다. */
        static final class Records {
            final Map<String, RunInfo> runs = new HashMap<>();
            final Map<String, String> groups = new HashMap<>();
            final Set<String> reachedEndRuns = new HashSet<>();
            final List<String> index = new ArrayList<>();
            String lockOwner;
        }

        /** 체크포인트 값(saved)은 인스턴스마다 따로 둔다. 실행 기록만 대상별로 공유한다. */
        final Records records = DURABLE.computeIfAbsent("memory-target", k -> new Records());
        boolean failBegin;

        @Override
        public RunInfo runInfo(String runId) {
            RunInfo r = records.runs.get(runId);
            return r == null ? null : new RunInfo(r.firstRun(), r.firstRunId(), r.copies(), true, records.groups.get(runId));
        }

        @Override
        public List<String> indexedRunIds() {
            return List.copyOf(records.index);
        }

        @Override
        public void acquireRunLock(String owner) {
            if (records.lockOwner != null) {
                throw new IllegalStateException("injected: run lock held");
            }
            records.lockOwner = owner;
        }

        @Override
        public void beginRun(String runId, boolean firstRun, String firstRunId, List<MigratedItem> preloadCopies) {
            if (failBegin) {
                throw new IllegalStateException("injected run record failure");
            }
            records.runs.put(runId, new RunInfo(firstRun, firstRunId, List.copyOf(preloadCopies), true, null));
            if (!records.index.contains(runId)) {
                records.index.add(runId);
            }
        }

        @Override
        public void endRun(String runId, Map<String, Long> runCounts) {
            releaseRunLock(runId);
        }

        @Override
        public void releaseRunLock(String owner) {
            if (owner.equals(records.lockOwner)) {
                records.lockOwner = null;
            }
        }

        @Override
        public void markRolledBack(List<String> runIds, Map<String, Long> rollbackCounts) {
            String group = String.join(",", runIds.stream().sorted().toList());
            for (String id : runIds) {
                records.groups.put(id, group);
            }
        }

        @Override
        public void markReachedEnd(String runId) {
            records.reachedEndRuns.add(runId);
        }

        @Override
        public boolean reachedEnd(String runId) {
            return records.reachedEndRuns.contains(runId);
        }

        @Override
        public Optional<Checkpoint> load() {
            loadCalls++;
            if (failLoad) {
                throw new IllegalStateException("injected load failure");
            }
            return Optional.ofNullable(saved);
        }

        @Override
        public void save(Checkpoint checkpoint) {
            saveCalls++;
            if (saveCalls == failSaveAt) {
                throw new IllegalStateException("injected checkpoint failure");
            }
            saved = checkpoint;
        }

        @Override
        public void clear() {
            clearCalls++;
            if (failClear) {
                throw new IllegalStateException("injected clear failure");
            }
            saved = null;
        }
    }

    // ---- RPL-601 M2: 원래 예외는 원인으로 붙이지 않고, 메시지·스택·억제 예외에 값이 없어야 한다 ----

    static final String LEAK_EMAIL = "probe.person@example.test";
    static final String LEAK_CONN = "jdbc:postgresql://probe_user:probe_pw@db.example.test:5432/identity";

    static String leakText() {
        return "email " + LEAK_EMAIL + " account " + ANN + " conn " + LEAK_CONN;
    }

    /** 예외, 원인, 억제된 예외를 모두 따라가며 메시지와 스택 전체 문자열에 값이 없는지 본다. */
    static void assertLeakFree(Throwable thrown) {
        java.util.ArrayDeque<Throwable> queue = new java.util.ArrayDeque<>();
        queue.add(thrown);
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        while (!queue.isEmpty()) {
            Throwable t = queue.poll();
            if (!seen.add(t)) {
                continue;
            }
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            String all = t + "\n" + sw;
            assertThat(all).doesNotContain(LEAK_EMAIL).doesNotContain(ANN.toString())
                    .doesNotContain(LEAK_CONN).doesNotContain("probe_pw");
            if (t.getCause() != null) {
                queue.add(t.getCause());
            }
            queue.addAll(java.util.Arrays.asList(t.getSuppressed()));
        }
        assertThat(thrown.getCause()).isNull();
        assertThat(thrown.getSuppressed()).isEmpty();
    }

    @Test
    void m2_sourceReadFailureKeepsNoValueAndNoCause() {
        MemorySource src = spy(new MemorySource(sample()));
        doThrow(new IllegalStateException(leakText())).when(src).readPage(anyString(), anyInt());
        IdentityTransferRunner runner = new IdentityTransferRunner(KEYER, src, new MemoryTarget(), new MemoryCheckpoint());
        Throwable thrown = catchThrowable(() -> runner.run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        assertThat(thrown).isInstanceOf(TransferException.class).hasMessageContaining("IllegalStateException");
        assertLeakFree(thrown);
    }

    @Test
    void m2_rollbackRunSourceReadFailureKeepsNoValueAndNoCause() {
        Snapshot s = sample();
        MemoryTarget tgt = new MemoryTarget();
        String runId = runIdOf(new IdentityTransferRunner(KEYER, new MemorySource(s), tgt, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemorySource src = spy(new MemorySource(s));
        doThrow(new IllegalStateException(leakText())).when(src).readPage(anyString(), anyInt());
        Throwable thrown = catchThrowable(() -> new IdentityTransferRunner(KEYER, src, tgt, new MemoryCheckpoint())
                .rollbackRun(runId, src, 2, true));
        assertThat(thrown).isInstanceOf(TransferException.class);
        assertLeakFree(thrown);
    }

    @Test
    void m2_writeFailureKeepsNoValueAndNoCause() {
        MemoryTarget tgt = spy(new MemoryTarget());
        doThrow(new IllegalStateException(leakText())).when(tgt).writeAllIfAbsent(anyList());
        Throwable thrown = catchThrowable(() -> new IdentityTransferRunner(KEYER, new MemorySource(sample()), tgt,
                new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        assertThat(thrown).isInstanceOf(TransferException.class);
        assertLeakFree(thrown);
    }

    @Test
    void m2_deleteFailureKeepsNoValueAndNoCause() {
        Snapshot s = sample();
        MemoryTarget tgt = new MemoryTarget();
        IdentityTransferRunner.RunResult run = new IdentityTransferRunner(KEYER, new MemorySource(s), tgt,
                new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryTarget spyTarget = spy(tgt);
        doThrow(new IllegalStateException(leakText())).when(spyTarget).deleteAccountGroupIfUnchanged(anyString(), anyList());
        Throwable thrown = catchThrowable(() -> new IdentityTransferRunner(KEYER, new MemorySource(s), spyTarget,
                new MemoryCheckpoint()).rollback(run.createdItems(), true));
        assertThat(thrown).isInstanceOf(TransferException.class).hasMessageContaining("되돌리기 중단");
        assertLeakFree(thrown);
    }

    @Test
    void m2_deleteThenPostCheckScanFailureKeepsNoValueAndNoCause() {
        Snapshot s = sample();
        MemoryTarget tgt = new MemoryTarget();
        IdentityTransferRunner.RunResult run = new IdentityTransferRunner(KEYER, new MemorySource(s), tgt,
                new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryTarget spyTarget = spy(tgt);
        doThrow(new IllegalStateException(leakText())).when(spyTarget).deleteAccountGroupIfUnchanged(anyString(), anyList());
        doCallRealMethod().doThrow(new IllegalStateException(leakText())).when(spyTarget).scanAccountGroups();
        Throwable thrown = catchThrowable(() -> new IdentityTransferRunner(KEYER, new MemorySource(s), spyTarget,
                new MemoryCheckpoint()).rollback(run.createdItems(), true));
        assertThat(thrown).isInstanceOf(TransferException.class).hasMessageContaining("확인 실패(확인 스캔:");
        assertLeakFree(thrown);
    }

    @Test
    void m2_postApplyScanFailureKeepsNoValueAndNoCause() {
        Snapshot s = sample();
        MemoryTarget tgt = new MemoryTarget();
        IdentityTransferRunner.RunResult run = new IdentityTransferRunner(KEYER, new MemorySource(s), tgt,
                new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryTarget spyTarget = spy(tgt);
        doCallRealMethod().doThrow(new IllegalStateException(leakText())).when(spyTarget).scanAccountGroups();
        Throwable thrown = catchThrowable(() -> new IdentityTransferRunner(KEYER, new MemorySource(s), spyTarget,
                new MemoryCheckpoint()).rollback(run.createdItems(), true));
        assertThat(thrown).isInstanceOf(TransferException.class).hasMessageContaining("되돌리기 뒤 확인 스캔 실패");
        assertLeakFree(thrown);
    }

    // ---- RPL-565 A3: 남은 항목 판정 단위 시험 ----

    private static MigratedItem identityItem(String pk, Map<String, Object> attributes) {
        return new MigratedItem(Table.IDENTITY, pk, "S", attributes);
    }

    @Test
    void leftoverRuleCountsOnlyItemsOwnedByTheAccountOrWithUnknownOwner() {
        String a = ANN.toString();
        String b = BOB.toString();
        // 상태 항목 없이 소속 불명 항목(K)만 남은 계정은 잔여다.
        assertThat(IdentityTransferRunner.countLeftoverAccounts(
                Map.of(a, List.of(identityItem("LEFTOVER#K", Map.of("ref", a)))), List.of(a), null)).isEqualTo(1);
        // 이 계정 소속 항목(ACCT#계정)만 남은 계정도 잔여다.
        assertThat(IdentityTransferRunner.countLeftoverAccounts(
                Map.of(a, List.of(identityItem("ACCT#" + a, Map.of()))), List.of(a), null)).isEqualTo(1);
        // 다른 계정 B 소속 항목이 값에 A의 UUID를 가진 것만으로는 A를 잔여로 세지 않는다(반례).
        assertThat(IdentityTransferRunner.countLeftoverAccounts(
                Map.of(a, List.of(identityItem("ACCT#" + b, Map.of("peer", a)))), List.of(a), null)).isZero();
        // 이 계정 자신의 상태 항목이 있으면 잔여가 아니다.
        assertThat(IdentityTransferRunner.countLeftoverAccounts(
                Map.of(a, List.of(new MigratedItem(Table.ACCOUNT_STATUS, a, null, Map.of()), identityItem("LEFTOVER#K", Map.of("ref", a)))),
                List.of(a), null)).isZero();
        // 원천 계정 목록에 있어도 묶음이 없으면 잔여가 아니다.
        assertThat(IdentityTransferRunner.countLeftoverAccounts(Map.of(), List.of(a), Set.of(a))).isZero();
    }

    // ---- RPL-565 A2/빠진 행: 필수 자격 증명 행이 없는 계정은 조용히 넘기지 않고 거절로 보고하며 항목을 쓰지 않는다 ----

    @Test
    void accountWithoutRequiredCredentialRowIsRejectedWithReasonAndNothingOfItIsWritten() {
        Snapshot base = sample();
        Snapshot source = new Snapshot(base.accounts(),
                base.credentials().stream().filter(c -> !c.accountId().equals(BOB)).toList(), base.externals());
        IdentityTransferRunner.RunResult run = runner(source, new MemoryTarget(), new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        IdentityTransferRunner.AccountResult bob = run.report().results().stream()
                .filter(r -> r.accountId().equals(BOB)).findFirst().orElseThrow();
        assertThat(bob.outcome()).isEqualTo(IdentityTransferRunner.Outcome.REJECTED);
        assertThat(bob.reasons()).anyMatch(r -> r.contains("MISSING_VALUE"));
        assertThat(run.createdItems()).noneMatch(i -> BOB.toString().equals(i.pk()) || ("ACCT#" + BOB).equals(i.pk()));
    }
    // RPL-565 체크포인트 식별: 대상·원천 식별값과 실행 ID 목록. 수정 전에는 이 시험들이 실패해야 한다.

    private static IdentityTransferRunner runnerWith(Snapshot source, String sourceId, MemoryTarget target,
                                                     MemoryCheckpoint checkpoint) {
        MemorySource src = new MemorySource(source);
        src.identity = sourceId;
        return new IdentityTransferRunner(KEYER, src, target, checkpoint);
    }

    @Test
    void checkpointFromAnotherTargetIsRejectedBeforeAnyWrite() {
        Snapshot source = sample();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        runner(source, new MemoryTarget(), checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryTarget other = new MemoryTarget();
        other.identity = "memory-target-other";
        assertThatThrownBy(() -> runnerWith(source, "memory-source", other, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(other.writeCalls).isZero();
        assertThat(other.store).isEmpty();
    }

    @Test
    void checkpointFromAnotherSourceIsRejectedBeforeAnyWrite() {
        Snapshot source = sample();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        MemoryTarget target = new MemoryTarget();
        runnerWith(source, "source-a", target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int before = target.writeCalls;
        assertThatThrownBy(() -> runnerWith(source, "source-b", target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isEqualTo(before);
    }

    @Test
    void legacyCheckpointWithoutIdentityIsRejectedAndNothingIsWritten() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("11111111-1111-4111-8111-111111111111", 1L, VERSION,
                Map.of("READ_ACCOUNT", 1L));
        assertThatThrownBy(() -> runner(sample(), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class)
                .hasMessageContaining("옛 형식");
        assertThat(target.writeCalls).isZero();
        assertThat(checkpoint.saveCalls).isZero();
    }

    @Test
    void blankTargetOrSourceIdentityIsRejectedBeforeAnyWrite() {
        Snapshot source = sample();
        MemoryTarget blankTarget = new MemoryTarget();
        blankTarget.identity = "";
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        assertThatThrownBy(() -> runner(source, blankTarget, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(blankTarget.writeCalls).isZero();
        assertThat(checkpoint.saveCalls).isZero();

        MemoryTarget target = new MemoryTarget();
        assertThatThrownBy(() -> runnerWith(source, "", target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void failingFirstCheckpointSaveMeansNoWriteAtAll() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.failSaveAt = 1;
        assertThatThrownBy(() -> runner(sample(), target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isZero();
        assertThat(target.store).isEmpty();
    }

    @Test
    void resumeKeepsEarlierRunIdsInOrderAndRunIdIsSavedBeforeWriting() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        List<String> ids = new ArrayList<>();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()), ids::add))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.runIds()).containsExactly(ids.get(0));
        target.failWriteAt = -1;
        runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()), ids::add);
        assertThat(ids).hasSize(2);
        assertThat(checkpoint.saved.runIds()).containsExactly(ids.get(0), ids.get(1));
    }
    // RPL-565 되돌리기 바인딩: 저장된 체크포인트가 다른 대상에 묶였으면 아무것도 지우기 전에 거절한다.

    @Test
    void rollbackBoundToAnotherTargetRefusesBeforeDeletingAnything() {
        Snapshot source = sample();
        MemoryTarget bound = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult run = runner(source, bound, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryTarget other = new MemoryTarget();
        other.identity = "memory-target-other";
        other.store.putAll(bound.store);
        int before = other.store.size();
        IdentityTransferRunner rollbackRunner = new IdentityTransferRunner(KEYER, new MemorySource(source), other, checkpoint);
        assertThatThrownBy(() -> rollbackRunner.rollback(run.createdItems(), true)).isInstanceOf(TransferException.class);
        assertThat(other.store).hasSize(before);
        assertThat(checkpoint.saved).isNotNull();
    }

    @Test
    void rollbackRunBoundToAnotherTargetRefusesBeforeDeletingAnything() {
        Snapshot source = sample();
        MemoryTarget bound = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        List<String> ids = new ArrayList<>();
        runner(source, bound, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()), ids::add);
        MemoryTarget other = new MemoryTarget();
        other.identity = "memory-target-other";
        other.store.putAll(bound.store);
        int before = other.store.size();
        IdentityTransferRunner rollbackRunner = new IdentityTransferRunner(KEYER, new MemorySource(source), other, checkpoint);
        assertThatThrownBy(() -> rollbackRunner.rollbackRun(ids.get(0), new MemorySource(source), 100, true))
                .isInstanceOf(TransferException.class);
        assertThat(other.store).hasSize(before);
        assertThat(checkpoint.saved).isNotNull();
    }

    @Test
    void rollbackWithLegacyCheckpointStillProceedsAndClearsIt() {
        // 옛 형식(대상 식별값 없음)은 되돌리기를 막지 않는다. 되돌리기는 표를 직접 비교해 지우므로 안전하다.
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult run = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        checkpoint.saved = new Checkpoint("11111111-1111-4111-8111-111111111111", 1L, VERSION, Map.of("READ_ACCOUNT", 1L));
        RollbackReport rolled = runner(source, target, checkpoint).rollback(run.createdItems(), true);
        assertThat(rolled.complete()).isTrue();
        assertThat(checkpoint.saved).isNull();
    }
    // ---- RPL-565 G-9: 사본 행이 있는 계정 ----

    private static MigratedItem plannedStatus(Snapshot source, UUID id) {
        return cleanRunStore(source).values().stream()
                .filter(i -> i.table() == Table.ACCOUNT_STATUS && id.toString().equals(i.pk()))
                .findFirst().orElseThrow();
    }

    private static List<MigratedItem> identityOf(MemoryTarget target, UUID id) {
        return target.store.values().stream()
                .filter(i -> i.table() == Table.IDENTITY && MemoryTarget.owns(i, id.toString())).toList();
    }

    @Test
    void g9_copyWithSameThreeValuesLoadsIdentityOnlyAndLeavesCopyUntouched() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        target.store.put(key(copy), copy);

        RunResult result = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(outcomeOf(result, BOB)).isEqualTo(Outcome.WRITTEN);
        assertThat(identityOf(target, BOB)).isNotEmpty();
        assertThat(identityOf(target, BOB).stream().filter(i -> i.sk() != null && i.sk().equals("PROFILE")).findFirst()
                .orElseThrow().attribute("xferStatusOrigin")).isEqualTo("COPY");
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy);
        RunResult rerun = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(rerun, BOB)).isEqualTo(Outcome.ALREADY_LOADED);
    }

    @Test
    void g9_copyDifferingInAnyOneOfThreeValuesIsQuarantinedAndNothingIsWrittenForIt() {
        Snapshot source = sample();
        MigratedItem planned = plannedStatus(source, BOB);
        List<MigratedItem> changes = List.of(
                planned.with("version", 99L),
                planned.with("accountStatus", "SYNTHETIC_OTHER"),
                planned.with("devAiAccess", "SYNTHETIC_OTHER"));
        for (MigratedItem copy : changes) {
            MemoryTarget target = new MemoryTarget();
            target.store.put(key(copy), copy);

            // 설계 4.3: 사본 행이 하나라도 다르면 적재를 시작하지 않는다. 점검이 쓰기 전에 멈춘다.
            assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                    .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                    .isInstanceOf(TransferException.class).hasMessageContaining("COPY_ROW_MISMATCH");
            assertThat(identityOf(target, BOB)).isEmpty();
            assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy);
        }
    }

    @Test
    void g9_copyWithRevocationTimestampsIsLoadedAndTimestampsAreKeptAcrossRollback() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("revokedAfter", 1_700_000_000L)
                .with("mcpRevokedAfter", 1_700_000_001L);
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();

        RunResult result = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(outcomeOf(result, BOB)).isEqualTo(Outcome.WRITTEN);
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy);

        RollbackReport rolled = runner(source, target, checkpoint).rollback(result.createdItems(), true);
        assertThat(rolled.complete()).isTrue();
        assertThat(identityOf(target, BOB)).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy);
    }

    @Test
    void g9_copyChangedBetweenCompareAndWriteWritesNothingForThatAccount() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB);
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        target.beforeConditionalWrite = () -> target.store.put(key(copy), copy.with("version", 99L));

        RunResult result = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(outcomeOf(result, BOB)).isEqualTo(Outcome.MISMATCH);
        assertThat(identityOf(target, BOB)).isEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy.with("version", 99L));
    }

    @Test
    void g9_copyAccountChangedAfterLoadIsNotRolledBackAndReportIsIncomplete() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB);
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult result = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem runtimeChanged = copy.with("version", 42L);
        target.store.put(key(copy), runtimeChanged);

        RollbackReport rolled = runner(source, target, checkpoint).rollback(result.createdItems(), true);

        assertThat(rolled.complete()).isFalse();
        assertThat(identityOf(target, BOB)).isNotEmpty();
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(runtimeChanged);
    }

    @Test
    void g9_createdStatusRowWhoseMarkerWasLostIsNotDeletedAndIsIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult result = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MigratedItem status = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        MigratedItem rewritten = status.without("xferRunId").without("xferWrittenVersion").with("version", 77L);
        target.store.put(key(status), rewritten);

        RollbackReport rolled = runner(source, target, checkpoint).rollback(result.createdItems(), true);

        assertThat(rolled.complete()).isFalse();
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(rewritten);
        assertThat(identityOf(target, BOB)).isNotEmpty();
    }

    @Test
    void g9_leftoverCountTreatsCopyRowOnlyAsNormalButNonStatusItemsOfDeletedAccountAsLeftover() {
        UUID account = BOB;
        MigratedItem copy = new MigratedItem(Table.ACCOUNT_STATUS, account.toString(), null,
                Map.of("version", 1L, "accountStatus", "INACTIVE", "devAiAccess", "GRANTED"));
        Map<String, List<MigratedItem>> groups = new LinkedHashMap<>();
        groups.put(account.toString(), List.of(copy));
        assertThat(IdentityTransferRunner.countLeftoverAccounts(groups, List.of(account.toString()),
                Set.of(account.toString()))).isZero();

        MigratedItem leftover = new MigratedItem(Table.IDENTITY, "ACCT#" + account, "PROFILE",
                Map.of("primaryEmail", "synthetic@example.test"));
        groups.put(account.toString(), List.of(copy, leftover));
        assertThat(IdentityTransferRunner.countLeftoverAccounts(groups, List.of(account.toString()),
                Set.of(account.toString()))).isEqualTo(1);
    }

    // ---- RPL-565 G-1: 이관 전체 되돌리기 (계약 3.10) ----

    private static IdentityTransferRunner.WholeRollbackReport wholeRollback(IdentityTransferRunner runner,
                                                                           List<String> ids,
                                                                           Snapshot source, boolean apply) {
        return runner.rollbackAllRuns(ids, firstRunCheck(storedCopies(ids)), new MemorySource(source), 2, apply, true);
    }

    @Test
    void g1_interruptedRunThenResumedRunThenWholeRollbackIsComplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        String first = checkpoint.saved.runIds().get(0);
        target.failWriteAt = -1;
        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String second = runIdOf(resumed);
        // 중단 뒤 목록은 앞 실행 id를 남기고, 이어 한 실행의 id를 뒤에 붙인다. 이 목록을 그대로 쓴다.
        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(first, second), source, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.reasons()).isEmpty();
        assertThat(report.accountsWithMarker()).isEqualTo(3);
        assertThat(target.store).isEmpty();
    }

    @Test
    void g1_zeroMarkerRunInTheListCountsAsNormalAndWholeRollbackCompletesAndClearsCheckpoint() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        String first = runIdOf(runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        // 두 번째 실행은 모두 이미 같아서 표식을 남기지 않는다. 같은 체크포인트를 써야 첫 실행의 표식이 목록에 든다.
        String second = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())).report().runId();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(first, second));

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, checkpoint),
                List.of(first, second), source, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(target.store).isEmpty();
        assertThat(checkpoint.saved).isNull();
    }

    @Test
    void g1_unknownRunIdIsRefusedBeforeAnyDeleteAndTheReasonIsNamed() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int before = target.store.size();

        // 실행 기록이 없는 id는 판정이 UNKNOWN_RUN_ID로 거절한다. 아무것도 지우지 않는다.
        assertThatThrownBy(() -> wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of("not-the-run"), source, true)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UNKNOWN_RUN_ID");
        assertThat(target.store).hasSize(before);
    }

    /** 쉼표가 든 실행 id는 목록 구분과 섞이므로 판정 전에 거절한다. 아무것도 지우지 않는다(NOTE 5). */
    @Test
    void rollbackRefusesARunIdThatContainsAComma() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        int before = target.store.size();
        assertThatThrownBy(() -> wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of("run-a,run-b"), source, true)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("쉼표");
        assertThat(target.store).hasSize(before);
    }

    @Test
    void g1_emptyOrBlankListIsRefusedBeforeAnyDelete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();
        IdentityTransferRunner runner = runner(source, target, new MemoryCheckpoint());

        assertThatThrownBy(() -> wholeRollback(runner, List.of(), source, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wholeRollback(runner, List.of(" "), source, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wholeRollback(runner, Arrays.asList(runId, null), source, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(target.store).hasSize(before);
        assertThat(target.deleteCalls).isZero();
    }

    @Test
    void g1_statusRowOfAnotherRunIsNotDeletedAndIsIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem annStatus = target.get(Table.ACCOUNT_STATUS, ANN.toString(), null).orElseThrow();
        MigratedItem otherRun = annStatus.with("xferRunId", "other-run");
        target.store.put(key(annStatus), otherRun);

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("MARKER_OUTSIDE_LIST");
        assertThat(target.store.values()).contains(otherRun);
    }

    @Test
    void g1_preloadedCopyRowRemainsAndWholeRollbackCompletes() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.copyRowsExpected()).isEqualTo(1);
        assertThat(report.copyRowsRemaining()).isEqualTo(1);
        assertThat(target.store.values()).containsExactly(copy);
    }

    @Test
    void g1_vanishedPreloadCopyIsIncompleteAndIsNotCreatedOrDeleted() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        target.store.remove(key(copy));

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("COPY_MISSING_OR_CHANGED");
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).isEmpty();
    }

    @Test
    void g1_changedPreloadCopyIsIncompleteAndKeptAsItIs() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem runtimeChanged = copy.with("version", 42L);
        target.store.put(key(copy), runtimeChanged);

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("COPY_MISSING_OR_CHANGED");
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(runtimeChanged);
    }

    @Test
    void g1_copyRowNotInThePreloadListIsIncomplete() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        target.store.put(key(copy), copy);

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("COPY_UNLISTED");
    }

    @Test
    void g1_changedAccountIsSkippedAndIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(key(bobStatus), bobStatus.with("version", 5L));

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("ROLLBACK_INCOMPLETE");
        assertThat(report.rollback().accountsSkippedChanged()).isEqualTo(1);
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(bobStatus.with("version", 5L));
    }

    @Test
    void g1_dryRunNeverCompletesAndDeletesNothing() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();

        IdentityTransferRunner.WholeRollbackReport report = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, false);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("NOT_APPLIED");
        assertThat(target.store).hasSize(before);
    }

    @Test
    void g1_secondWholeRollbackGivesTheSameResultWithNothingLeftToDelete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        assertThat(wholeRollback(runner(source, target, new MemoryCheckpoint()), List.of(runId), source, true)
                .complete()).isTrue();

        IdentityTransferRunner.WholeRollbackReport again = wholeRollback(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
    }

    @Test
    void g1_failureMidWayKeepsTheListAndRerunCompletes() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(runId));
        target.failDeleteAt = 2;

        assertThatThrownBy(() -> wholeRollback(runner(source, target, checkpoint), List.of(runId), source, true))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved).isNotNull();
        assertThat(checkpoint.saved.runIds()).containsExactly(runId);

        target.failDeleteAt = -1;
        IdentityTransferRunner.WholeRollbackReport rerun = wholeRollback(runner(source, target, checkpoint),
                List.of(runId), source, true);
        assertThat(rerun.complete()).isTrue();
        assertThat(checkpoint.saved).isNull();
    }

    @Test
    void g1_singleRunRollbackKeepsOtherRunIdsAndResetsThePosition() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        String first = runIdOf(runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        String second = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())).report().runId();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(first, second));

        runner(source, target, checkpoint).rollbackRun(first, new MemorySource(source), 2, true);

        assertThat(checkpoint.saved).isNotNull();
        assertThat(checkpoint.saved.runIds()).containsExactly(second);
        assertThat(checkpoint.saved.lastAccountId()).isEmpty();
        assertThat(checkpoint.saved.processed()).isZero();
    }

    @Test
    void g1_singleRunRollbackOfTheLastRunClearsTheCheckpoint() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String only = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(only));

        runner(source, target, checkpoint).rollbackRun(only, new MemorySource(source), 2, true);

        assertThat(checkpoint.saved).isNull();
    }

    @Test
    void g1_secondRollbackOfCopyAccountCountsAsAlreadyAbsentNotChanged() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        RunResult result = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        RollbackReport first = runner(source, target, new MemoryCheckpoint()).rollback(result.createdItems(), true);
        assertThat(first.complete()).isTrue();

        RollbackReport second = runner(source, target, new MemoryCheckpoint()).rollback(result.createdItems(), true);

        assertThat(second.accountsSkippedChanged()).isZero();
        assertThat(second.accountsAlreadyAbsent()).isEqualTo(3);
        assertThat(target.store.values()).containsExactly(copy);
    }

    @Test
    void g1_rollbackRunWithMixedCopyAndCreatedAccountsDeletesOnlyTheRunItemsAndKeepsTheCopy() {
        Snapshot source = sample();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        MemoryTarget target = new MemoryTarget();
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));

        IdentityTransferRunner.RecoveryReport report = runner(source, target, new MemoryCheckpoint())
                .rollbackRun(runId, new MemorySource(source), 2, true);

        assertThat(report.accountsWithMarker()).isEqualTo(3);
        assertThat(report.rollback().accountsTargeted()).isEqualTo(3);
        assertThat(report.fullyRolledBack()).isTrue();
        assertThat(target.store.values()).containsExactly(copy);
    }

    // ---- RPL-565 PR 215 수정: MAJOR-1·2·3, MINOR-1·2·3·4, NOTE 4 ----

    private static final UUID UNRELATED = UUID.fromString("99999999-9999-4999-8999-999999999999");

    private static IdentityTransferRunner.WholeRollbackReport wholeOperator(IdentityTransferRunner runner,
                                                                           List<String> ids,
                                                                           Snapshot source, boolean apply) {
        return runner.rollbackAllRuns(ids, firstRunCheck(storedCopies(ids)), new MemorySource(source), 2, apply, true);
    }

    private static MigratedItem copyOf(Snapshot source, long revoked) {
        return plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros").with("revokedAfter", revoked);
    }

    @Test
    void r2_major1_rtRowLeftInTheDeleteWindowMakesTheCopyAccountIncompleteOnFirstAndSecondRun() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem rt = identityItem("RT#LEFT", Map.of("accountId", BOB.toString()));
        boolean[] done = {false};
        target.afterDelete = () -> {
            if (!done[0]) {
                done[0] = true;
                target.store.put(key(rt), rt);
            }
        };

        IdentityTransferRunner.WholeRollbackReport first = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);
        assertThat(first.complete()).isFalse();
        assertThat(first.reasons()).contains("ACCOUNT_ITEMS_LEFT");

        target.afterDelete = null;
        IdentityTransferRunner.WholeRollbackReport second = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);
        assertThat(second.complete()).isFalse();
        assertThat(second.reasons()).contains("ACCOUNT_ITEMS_LEFT");
        assertThat(target.store.values()).contains(rt);
    }

    @Test
    void r2_major1_profileGoneButEmailOrLoginLeftOnCopyAccountIsIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem copy = plannedStatus(source, BOB).with("updatedAt", 1L).without("updatedAtMicros");
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem profile = target.get(Table.IDENTITY, "ACCT#" + BOB, "PROFILE").orElseThrow();
        target.store.remove(key(profile));
        assertThat(identityOf(target, BOB)).isNotEmpty();

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("ACCOUNT_ITEMS_LEFT");
    }

    @Test
    void r2_major2_failureMidWayResetsPositionAndKeepsRunIds() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(CAROL.toString(), 9L, VERSION, Map.of("READ_ACCOUNT", 3L),
                "memory-source", target.targetIdentity(), List.of(runId));
        target.failDeleteAt = 2;

        assertThatThrownBy(() -> wholeOperator(runner(source, target, checkpoint), List.of(runId), source, true))
                .isInstanceOf(TransferException.class);

        assertThat(checkpoint.saved.lastAccountId()).isEmpty();
        assertThat(checkpoint.saved.processed()).isZero();
        assertThat(checkpoint.saved.counts()).isEmpty();
        assertThat(checkpoint.saved.runIds()).containsExactly(runId);
    }

    @Test
    void r2_major2_writeRunAfterIncompleteWholeRollbackRecopiesFromTheStart() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(CAROL.toString(), 3L, VERSION, Map.of("READ_ACCOUNT", 3L, "WRITTEN", 3L),
                "memory-source", target.targetIdentity(), List.of(runId));
        target.failDeleteAt = 2;
        assertThatThrownBy(() -> wholeOperator(runner(source, target, checkpoint), List.of(runId), source, true))
                .isInstanceOf(TransferException.class);
        target.failDeleteAt = -1;

        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(resumed.report().readFromStart()).isTrue();
        assertThat(resumed.report().complete()).isTrue();
        assertThat(identityOf(target, ANN)).isNotEmpty();
        assertThat(identityOf(target, BOB)).isNotEmpty();
        assertThat(identityOf(target, CAROL)).isNotEmpty();
    }

    @Test
    void r2_major3_copyRevokedTimestampLoweredIsIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem copy = copyOf(source, 100L);
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        target.store.put(key(copy), copy.with("revokedAfter", 50L));

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("COPY_MISSING_OR_CHANGED");
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(copy.with("revokedAfter", 50L));
    }

    @Test
    void r2_major3_copyRevokedTimestampDeletedIsIncomplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem copy = copyOf(source, 100L);
        target.store.put(key(copy), copy);
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem noRevoked = copy.without("revokedAfter");
        target.store.put(key(copy), noRevoked);

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("COPY_MISSING_OR_CHANGED");
    }

    @Test
    void r2_minor1_unrelatedCopyLikeRowOutsideTheSourceDoesNotBlockCompletion() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem unrelated = new MigratedItem(Table.ACCOUNT_STATUS, UNRELATED.toString(), null,
                Map.of("version", 1L, "accountStatus", "ACTIVE", "devAiAccess", "GRANTED"));
        target.store.put(key(unrelated), unrelated);

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.reasons()).isEmpty();
        assertThat(target.store.values()).containsExactly(unrelated);
    }

    @Test
    void r2_minor2_listDifferentFromCheckpointIsRefusedBeforeAnyDelete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String first = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(first, "other-run"));

        assertThatThrownBy(() -> wholeRollback(runner(source, target, checkpoint), List.of(first), source, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(target.store).hasSize(before);
        assertThat(target.deleteCalls).isZero();
    }

    @Test
    void r2_minor2_noCheckpointWithoutTheOperatorOptionIsRefusedBeforeAnyDelete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();

        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .rollbackAllRuns(List.of(runId), firstRunCheck(List.of()), new MemorySource(source), 2, true, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(target.store).hasSize(before);
        assertThat(target.deleteCalls).isZero();
    }

    @Test
    void r2_minor2_rerunAfterCompletionWithOperatorListGivesTheSameResult() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(runId));
        assertThat(wholeOperator(runner(source, target, checkpoint), List.of(runId), source, true).complete())
                .isTrue();
        assertThat(checkpoint.saved).isNull();

        IdentityTransferRunner.WholeRollbackReport again = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(again.complete()).isTrue();
        assertThat(again.rollback().accountsTargeted()).isZero();
    }

    @Test
    void r2_minor3_reportCountsPerRunIdWithoutAccountIdentifiers() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint shared = new MemoryCheckpoint();
        String first = runIdOf(runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        String second = runner(source, target, shared).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())).report().runId();

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(first, second), source, true);

        assertThat(report.complete()).isTrue();
        IdentityTransferRunner.RunSummary f = report.runs().stream().filter(r -> r.runId().equals(first)).findFirst().orElseThrow();
        IdentityTransferRunner.RunSummary s = report.runs().stream().filter(r -> r.runId().equals(second)).findFirst().orElseThrow();
        assertThat(f.markedAccounts()).isEqualTo(3);
        assertThat(f.deleted()).isEqualTo(3);
        assertThat(f.skipped()).isZero();
        assertThat(f.alreadyAbsent()).isZero();
        assertThat(s.markedAccounts()).isZero();
        assertThat(report.toString()).doesNotContain(ANN.toString()).doesNotContain(BOB.toString());
    }

    @Test
    void r2_minor4_singleRunFailureAfterDeleteKeepsTheRunIdInTheCheckpoint() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(runId, "other-run"));
        target.failDeleteAt = 2;

        assertThatThrownBy(() -> runner(source, target, checkpoint).rollbackRun(runId, new MemorySource(source), 2, true))
                .isInstanceOf(TransferException.class);

        assertThat(checkpoint.saved.runIds()).contains(runId);
    }

    @Test
    void r2_note4_realR1ThenOnlyR2IsIncompleteBecauseR1MarkersRemain() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        String first = checkpoint.saved.runIds().get(0);
        target.failWriteAt = -1;
        String second = runIdOf(runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(second), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("MARKER_OUTSIDE_LIST");
        assertThat(target.store.values().stream().anyMatch(i -> first.equals(i.attribute("xferRunId")))).isTrue();
    }

    // ---- RPL-565 PR 215 재검수 (커밋 A): MINOR-1~4, NOTE 3, 전용 시험 ----

    @Test
    void a_minor1_revokePendingOfUnrelatedAccountDoesNotBlockWholeRollback() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem pending = identityItem("REVOKE_PENDING#" + UNRELATED, Map.of("createdAt", 1L));
        target.store.put(key(pending), pending);

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isTrue();
        assertThat(report.reasons()).isEmpty();
        assertThat(target.store.values()).containsExactly(pending);
    }

    @Test
    void a_minor1_revokePendingOfSourceAccountStillBlocksWholeRollback() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem pending = identityItem("REVOKE_PENDING#" + BOB, Map.of("createdAt", 1L));
        target.store.put(key(pending), pending);

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("ACCOUNT_ITEMS_LEFT");
        assertThat(target.store.values()).contains(pending);
    }

    @Test
    void a_minor2_unconvertibleSourceAccountIsReportedAsSourceUnconvertibleNotUnverifiable() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        // 원천의 CAROL이 미매핑 상태라 변환이 거부된다. 한 번도 쓰이지 않은 계정이다.
        Snapshot broken = replaceAccount(source, new AccountRow(CAROL, "WITHDRAWN", CAROL_EMAIL,
                1_700_000_250_000_000L, 1_700_000_250_000_000L, 2L, null));

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(broken, target, new MemoryCheckpoint()),
                List.of(runId), broken, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("SOURCE_UNCONVERTIBLE");
        assertThat(report.reasons()).doesNotContain("UNVERIFIABLE");
    }

    @Test
    void a_minor3_checkpointClearedIsTrueOnlyWhenTheCheckpointWasActuallyCleared() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(runIdOf(run), "other-run"));
        MemoryCheckpoint incomplete = checkpoint;
        target.store.put(key(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow()),
                target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow().with("version", 5L));

        RollbackReport partial = runner(source, target, incomplete).rollback(run.createdItems(), true);
        assertThat(partial.complete()).isFalse();
        assertThat(partial.checkpointCleared()).isFalse();
        assertThat(incomplete.saved.runIds()).contains(runIdOf(run));

        MemoryCheckpoint only = new MemoryCheckpoint();
        MemoryTarget clean = new MemoryTarget();
        RunResult cleanRun = runner(source, clean, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        only.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", clean.targetIdentity(),
                List.of(runIdOf(cleanRun)));
        RollbackReport done = runner(source, clean, only).rollback(cleanRun.createdItems(), true);
        assertThat(done.complete()).isTrue();
        assertThat(done.checkpointCleared()).isTrue();
        assertThat(only.saved).isNull();
    }

    @Test
    void a_minor4_writeRunAfterACompletedRunStartsFromTheBeginningAndReadsEverything() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult first = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        assertThat(checkpoint.saved).isNotNull();
        assertThat(checkpoint.saved.runIds()).contains(runIdOf(first));

        RunResult second = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(second.report().readFromStart()).isTrue();
        assertThat(second.report().cumulative(Outcome.ALREADY_LOADED)).isEqualTo(3L);
        assertThat(second.report().complete()).isTrue();
        assertThat(checkpoint.saved.runIds()).contains(runIdOf(first), second.report().runId());
    }

    @Test
    void a_minor4_interruptedRunStillResumesFromItsPosition() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved.lastAccountId()).isNotEmpty();
        target.failWriteAt = -1;

        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(resumed.report().readFromStart()).isFalse();
        assertThat(resumed.report().resumed()).isTrue();
        assertThat(resumed.report().complete()).isTrue();
    }

    @Test
    void a_scanFailureKeepsAnEndCursorCheckpointUnchanged() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(CAROL.toString(), 3L, VERSION, Map.of("READ_ACCOUNT", 3L),
                "memory-source", target.targetIdentity(), List.of(runIdOf(run)));
        Checkpoint before = checkpoint.saved;
        target.failScanAt = 1;

        assertThatThrownBy(() -> runner(source, target, checkpoint).rollback(run.createdItems(), true))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved).isSameAs(before);
    }

    @Test
    void a_runMarkerLeftOnAnUnrelatedItemIsReportedAsRunMarkerLeft() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MigratedItem stray = identityItem("OTHER#STRAY", Map.of("accountId", UNRELATED.toString(), "xferRunId", runId));
        target.store.put(key(stray), stray);

        IdentityTransferRunner.WholeRollbackReport report = wholeOperator(runner(source, target, new MemoryCheckpoint()),
                List.of(runId), source, true);

        assertThat(report.complete()).isFalse();
        assertThat(report.reasons()).contains("RUN_MARKER_LEFT");
        assertThat(target.store.values()).contains(stray);
    }

    @Test
    void a_writeRunAfterASkippedAccountRestartsFromTheBeginningAndDoesNotReportComplete() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of(runId));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(key(bobStatus), bobStatus.with("version", 5L));
        IdentityTransferRunner.WholeRollbackReport rolled = wholeOperator(runner(source, target, checkpoint),
                List.of(runId), source, true);
        assertThat(rolled.complete()).isFalse();

        RunResult again = runner(source, target, checkpoint).run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        assertThat(again.report().readFromStart()).isTrue();
        assertThat(outcomeOf(again, ANN)).isEqualTo(Outcome.WRITTEN);
        assertThat(outcomeOf(again, CAROL)).isEqualTo(Outcome.WRITTEN);
        assertThat(again.report().complete()).isFalse();
    }

    // ---- RPL-565 G-4: 적재 전 읽기 전용 검사 ----

    @BeforeEach
    void clearDurableRunRecordsOfEachTest() {
        MemoryCheckpoint.DURABLE.clear();
    }

    @Test
    void g4_stagingFirstRunStopsOnKeylessItemAndWritesNothing() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem keyless = identityItem("OTHER#KEYLESS", Map.of("note", "synthetic"));
        target.store.put(key(keyless), keyless);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();

        assertThat(report.stagingChecked()).isTrue();
        assertThat(report.stagingLeftover()).isEqualTo(1L);
        assertThat(report.keylessItems()).isEqualTo(1L);
        assertThat(report.reasons()).containsExactly("STAGING_NOT_EMPTY");
        assertThat(report.clear()).isFalse();
        assertThat(target.writeCalls).isZero();
        assertThat(target.store.values()).containsExactly(keyless);
    }

    @Test
    void g4_runMarkerOfUnrelatedAccountStopsFirstRunAndCountsOnly() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem stray = identityItem("OTHER#STRAY", Map.of("accountId", UNRELATED.toString(), "xferRunId", "old-run"));
        target.store.put(key(stray), stray);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();

        assertThat(report.runMarkerItems()).isEqualTo(1L);
        assertThat(report.reasons()).contains("RUN_MARKER_PRESENT", "STAGING_NOT_EMPTY");
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void g4_resumeAndCheckRunsSkipStagingZeroCheckButStillSeeMarkers() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of("earlier-run"));
        MigratedItem leftover = identityItem("OTHER#NOMARK", Map.of("note", "member-service"));
        target.store.put(key(leftover), leftover);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, checkpoint).preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();

        assertThat(report.stagingChecked()).isFalse();
        assertThat(report.reasons()).doesNotContain("STAGING_NOT_EMPTY");
        assertThat(report.clear()).isTrue();
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void g4_memberServiceRowWithoutMarkerDoesNotBlockStagingCheck() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem profile = identityItem("ACCT#" + UNRELATED, Map.of("displayName", "member"));
        target.store.put(key(profile), profile);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of("earlier-run"));

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, checkpoint).preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of()).report();

        assertThat(report.runMarkerItems()).isZero();
        assertThat(report.xferItems()).isZero();
        assertThat(report.clear()).isTrue();
    }

    @Test
    void g4_syntheticCopyRowsAreExcludedFromStagingCount() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem copyStatus = new MigratedItem(Table.ACCOUNT_STATUS, BOB.toString(), null,
                Map.of("version", 1L, "accountStatus", "INACTIVE", "devAiAccess", "GRANTED"));
        target.store.put(key(copyStatus), copyStatus);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of(copyStatus)).report();

        assertThat(report.stagingLeftover()).isZero();
        assertThat(report.reasons()).isEmpty();
    }

    // ---- RPL-565 G-4 완성: 적재 전 점검의 나머지 기준 ----

    @Test
    void g4_stagingKindOnOperatingTableStopsTheWriteBeforeAnythingIsWritten() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem leftover = identityItem("OTHER#LEFT", Map.of("note", "member-service"));
        target.store.put(key(leftover), leftover);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();

        IdentityTransferRunner.PreloadCheck check = runner(source, target, checkpoint)
                .preloadCheck(IdentityTransferRunner.PreloadKind.STAGING, List.of());
        assertThat(check.report().reasons()).contains("STAGING_NOT_EMPTY");

        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.STAGING, List.of())))
                .isInstanceOf(TransferException.class).hasMessageContaining("STAGING_NOT_EMPTY");
        assertThat(target.writeCalls).isZero();
        assertThat(checkpoint.saved).isNull();
        assertThat(target.store.values()).containsExactly(leftover);
    }

    @Test
    void g4_dryRunIsNotBlockedByTheStagingZeroCheck() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem leftover = identityItem("OTHER#LEFT", Map.of("note", "member-service"));
        target.store.put(key(leftover), leftover);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(null, List.of()).report();

        assertThat(report.stagingChecked()).isFalse();
        assertThat(report.reasons()).doesNotContain("STAGING_NOT_EMPTY");
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void g4_sessionAndTokenItemsOfASourceAccountCountAsItsItems() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem session = identityItem("GSESS#" + ANN, Map.of("note", "session"));
        MigratedItem token = identityItem("GSESS_TOKEN#synthetic-hash", Map.of("accountId", ANN.toString()));
        target.store.put(key(session), session);
        target.store.put(key(token), token);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.sourceAccountItems()).isEqualTo(2L);
        assertThat(report.reasons()).contains("SOURCE_ACCOUNT_ITEM");
        assertThat(report.toString()).doesNotContain(ANN.toString());
    }

    @Test
    void g4_sameEmailOnTwoSourceAccountsIsDuplicateKey() {
        Snapshot shared = replaceAccount(sample(),
                new AccountRow(BOB, "INACTIVE", ANN_EMAIL, 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "GRANTED"));
        MemoryTarget target = new MemoryTarget();

        IdentityTransferRunner.PreloadCheckReport report = runner(shared, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.sourceDuplicateKeys()).isPositive();
        assertThat(report.reasons()).contains("SOURCE_DUPLICATE_KEY");
        assertThatThrownBy(() -> runner(shared, target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class).hasMessageContaining("SOURCE_DUPLICATE_KEY");
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void g4_targetReadFailureIsNotAPassAndWritesNothing() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        target.failAllItems = true;

        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()))
                .isInstanceOf(TransferException.class);
        assertThatThrownBy(() -> runner(source, target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void g4_xferItemBlocksTheStartEvenWhenItHasNoAccountNumber() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem xfer = identityItem("XFER#old-tool", Map.of("note", "old"));
        target.store.put(key(xfer), xfer);

        IdentityTransferRunner.PreloadCheckReport report = runner(source, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.xferItems()).isEqualTo(1L);
        assertThat(report.reasons()).contains("XFER_ITEM_PRESENT");
    }

    @Test
    void g4_unconvertibleSourceAccountIsCountedAndFollowsRejectedHandling() {
        Snapshot broken = replaceAccount(sample(), new AccountRow(CAROL, "WITHDRAWN", CAROL_EMAIL,
                1_700_000_250_000_000L, 1_700_000_250_000_000L, 2L, null));

        IdentityTransferRunner.PreloadCheckReport report = runner(broken, new MemoryTarget(), new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.sourceUnconvertible()).isEqualTo(1L);
        assertThat(report.reasons()).doesNotContain("SOURCE_UNCONVERTIBLE");
        assertThat(report.clear()).isTrue();
    }

    @Test
    void g4_preloadListKeepsFiveValuesAndRoundTripsIntoWholeRollback() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        MigratedItem bobCopy = new MigratedItem(Table.ACCOUNT_STATUS, BOB.toString(), null,
                Map.of("version", 1L, "accountStatus", "INACTIVE", "devAiAccess", "GRANTED",
                        "revokedAfter", 5L, "mcpRevokedAfter", 6L, "updatedAt", 7L));
        MigratedItem extraCopy = new MigratedItem(Table.ACCOUNT_STATUS, UNRELATED.toString(), null,
                Map.of("version", 2L, "accountStatus", "ACTIVE", "devAiAccess", "NONE"));
        target.store.put(key(bobCopy), bobCopy);
        target.store.put(key(extraCopy), extraCopy);

        IdentityTransferRunner.PreloadCheck check = runner(source, target, checkpoint)
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());

        assertThat(check.report().clear()).isTrue();
        assertThat(check.report().copyRowsCompared()).isEqualTo(1L);
        assertThat(check.report().targetOnlyAccounts()).isEqualTo(1L);
        // 대상에만 있는 UNRELATED는 목록에 넣지 않는다(MINOR-2). 원천 계정 BOB의 사본 행 하나만 남는다.
        assertThat(check.preloadCopies()).hasSize(1);
        assertThat(check.preloadCopies()).allSatisfy(c -> assertThat(c.attributes().keySet())
                .isSubsetOf(IdentityTransferRunner.COPY_JUDGE_ATTRS));
        assertThat(check.toString()).doesNotContain(BOB.toString()).doesNotContain(UNRELATED.toString());

        RunResult run = runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));
        String runId = runIdOf(run);
        IdentityTransferRunner.WholeRollbackReport rolled = wholeRollback(runner(source, target, checkpoint),
                List.of(runId), check, source, true);

        assertThat(rolled.complete()).isTrue();
        assertThat(target.store.get(key(bobCopy))).isNotNull();
        assertThat(target.store.get(key(extraCopy))).isNotNull();
    }

    @Test
    void m2_unconvertibleSourceAccountCopyRowIsInFrontPartOfPreloadList() {
        Snapshot broken = replaceAccount(sample(), new AccountRow(CAROL, "WITHDRAWN", CAROL_EMAIL,
                1_700_000_250_000_000L, 1_700_000_250_000_000L, 2L, null));
        MemoryTarget target = new MemoryTarget();
        MigratedItem carolCopy = new MigratedItem(Table.ACCOUNT_STATUS, CAROL.toString(), null,
                Map.of("version", 2L, "accountStatus", "SUSPENDED", "devAiAccess", "NONE"));
        target.store.put(key(carolCopy), carolCopy);

        IdentityTransferRunner.PreloadCheck check = runner(broken, target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());

        assertThat(check.report().sourceUnconvertible()).isEqualTo(1L);
        assertThat(check.preloadCopies()).extracting(MigratedItem::pk).containsExactly(CAROL.toString());
    }

    @Test
    void m2_targetOnlyAccountIsNotInPreloadListAndItsLaterChangeDoesNotBlockWholeRollback() {
        assertTargetOnlyLaterChangeDoesNotBlockRollback(false);
    }

    @Test
    void m2_targetOnlyAccountRemovedAfterLoadDoesNotBlockWholeRollback() {
        assertTargetOnlyLaterChangeDoesNotBlockRollback(true);
    }

    private static void assertTargetOnlyLaterChangeDoesNotBlockRollback(boolean remove) {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        MigratedItem extraCopy = new MigratedItem(Table.ACCOUNT_STATUS, UNRELATED.toString(), null,
                Map.of("version", 2L, "accountStatus", "ACTIVE", "devAiAccess", "NONE"));
        target.store.put(key(extraCopy), extraCopy);

        IdentityTransferRunner.PreloadCheck check = runner(source, target, checkpoint)
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());
        assertThat(check.preloadCopies()).extracting(MigratedItem::pk).doesNotContain(UNRELATED.toString());
        assertThat(check.report().targetOnlyAccounts()).isEqualTo(1L);

        String runId = runIdOf(runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        // 남의 계정이 바뀌거나 사라져도 전체 되돌리기는 끝나야 한다.
        if (remove) {
            target.store.remove(key(extraCopy));
        } else {
            target.store.put(key(extraCopy), new MigratedItem(Table.ACCOUNT_STATUS, UNRELATED.toString(), null,
                    Map.of("version", 9L, "accountStatus", "SUSPENDED", "devAiAccess", "NONE")));
        }
        IdentityTransferRunner.WholeRollbackReport rolled = wholeRollback(runner(source, target, checkpoint),
                List.of(runId), check, source, true);

        assertThat(rolled.complete()).isTrue();
    }

    @Test
    void m4_sourceRowsThatDoNotMatchDeclaredTotalsBlockAsSourceIncomplete() {
        IdentityTransferRunner.PreloadCheckReport report = runnerOver(
                new TotalsOverride(sample(), new SourceTotals(4, 3, 1)), new MemoryTarget(), new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.reasons()).containsExactly("SOURCE_INCOMPLETE");
        assertThat(report.clear()).isFalse();
    }

    @Test
    void m4_totalsThatChangedDuringTheCheckBlockAsSourceIncomplete() {
        IdentityTransferRunner.PreloadCheckReport report = runnerOver(
                new TotalsOverride(sample(), new SourceTotals(3, 3, 1), new SourceTotals(3, 3, 2)),
                new MemoryTarget(), new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.reasons()).containsExactly("SOURCE_INCOMPLETE");
    }

    @Test
    void m4_unknownSourceTotalsBlockAsSourceIncomplete() {
        IdentityTransferRunner.PreloadCheckReport report = runnerOver(new UnknownTotals(sample()),
                new MemoryTarget(), new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.reasons()).containsExactly("SOURCE_INCOMPLETE");
    }

    @Test
    void m4_matchingTotalsAreNotBlocked() {
        IdentityTransferRunner.PreloadCheckReport report = runnerOver(
                new TotalsOverride(sample(), new SourceTotals(3, 3, 1)), new MemoryTarget(), new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.clear()).isTrue();
    }

    @Test
    void m1_operatingCheckIsNotBlockedByStagingLeftoverUntilG6AndCountsKeylessItems() {
        MemoryTarget target = new MemoryTarget();
        MigratedItem leftover = identityItem("OTHER#LEFT", Map.of());
        target.store.put(key(leftover), leftover);

        IdentityTransferRunner.PreloadCheckReport report = runner(sample(), target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of()).report();

        assertThat(report.stagingChecked()).isFalse();
        assertThat(report.clear()).isTrue();
        assertThat(report.keylessItems()).isEqualTo(1L);
    }

    @Test
    void m1_rateLimitAndMailLimitItemsDoNotBlockTheOperatingFirstRun() {
        MemoryTarget target = new MemoryTarget();
        MigratedItem rateLimit = identityItem("RL#login#synthetic", Map.of("count", 1L));
        MigratedItem mailLimit = identityItem("MAILLIMIT#synthetic", Map.of("count", 2L));
        target.store.put(key(rateLimit), rateLimit);
        target.store.put(key(mailLimit), mailLimit);

        IdentityTransferRunner.PreloadCheck check = runner(sample(), target, new MemoryCheckpoint())
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());

        assertThat(check.report().clear()).isTrue();
        assertThat(check.report().keylessItems()).isEqualTo(2L);
    }

    @Test
    void m3_writeRunHandsOverThePreloadListBeforeTheFirstWriteAndKeepsItInTheResult() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        List<IdentityTransferRunner.PreloadCheck> handed = new ArrayList<>();
        List<Integer> sizeAtHandover = new ArrayList<>();

        RunResult run = runner(sample(), target, checkpoint).run(
                Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()),
                runId -> { },
                check -> {
                    sizeAtHandover.add(target.store.size());
                    handed.add(check);
                });

        assertThat(handed).hasSize(1);
        assertThat(sizeAtHandover).containsExactly(0);
        assertThat(handed.get(0).firstRun()).isTrue();
        assertThat(run.preload()).contains(handed.get(0));
    }

    @Test
    void m3_failingPreloadHandoverWritesNothingAndSavesNoCheckpoint() {
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();

        assertThatThrownBy(() -> runner(sample(), target, checkpoint).run(
                Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()),
                runId -> { },
                check -> {
                    throw new IllegalStateException("handover failed");
                })).isInstanceOf(IllegalStateException.class);

        assertThat(target.store).isEmpty();
        assertThat(checkpoint.load()).isEmpty();
    }

    @Test
    void m3_checkAfterAnEarlierRunIsNotAFirstRun() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        runner(source, target, checkpoint).run(
                Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of()));

        IdentityTransferRunner.PreloadCheck check = runner(source, target, checkpoint)
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());

        assertThat(check.firstRun()).isFalse();
    }

    @Test
    void m5_freshCheckAfterLosingTheCheckpointIsRefusedByRollbackBeforeDeleting() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        String runId = runIdOf(runner(source, target, new MemoryCheckpoint())
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();
        // 체크포인트를 잃은 뒤 새로 만든 점검은 firstRun이 참이다. 하지만 실행 표식이 남아 점검을 통과하지 못한다.
        MemoryCheckpoint lost = new MemoryCheckpoint();
        IdentityTransferRunner.PreloadCheck fresh = runner(source, target, lost)
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());
        assertThat(fresh.firstRun()).isTrue();
        assertThat(fresh.report().clear()).isFalse();

        assertThatThrownBy(() -> wholeRollback(runner(source, target, lost), List.of(runId), fresh, source, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(target.store).hasSize(before);
    }

    @Test
    void m3_rollbackRefusesAPreloadListNotFromAFirstRunBeforeDeletingAnything() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        IdentityTransferRunner.PreloadCheck firstRun = runner(source, target, checkpoint)
                .preloadCheck(IdentityTransferRunner.PreloadKind.OPERATING, List.of());
        String runId = runIdOf(runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())));
        int before = target.store.size();
        IdentityTransferRunner.PreloadCheck notFirstRun = new IdentityTransferRunner.PreloadCheck(
                firstRun.report(), firstRun.preloadCopies(), false);

        assertThatThrownBy(() -> wholeRollback(runner(source, target, checkpoint), List.of(runId), notFirstRun,
                source, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(target.store).hasSize(before);
    }

    @Test
    void g4_refusedStartLeavesTheCheckpointObjectAndTheTargetUnchanged() {
        Snapshot source = sample();
        MemoryTarget target = new MemoryTarget();
        MigratedItem leftover = identityItem("OTHER#LEFT", Map.of("xferRunId", "not-listed-run"));
        target.store.put(key(leftover), leftover);
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint("", 0L, VERSION, Map.of(), "memory-source", target.targetIdentity(),
                List.of("earlier-run"));
        Checkpoint before = checkpoint.saved;
        Map<String, MigratedItem> storeBefore = new LinkedHashMap<>(target.store);

        assertThatThrownBy(() -> runner(source, target, checkpoint)
                .run(Options.write(VERSION, IdentityTransferRunner.PreloadKind.OPERATING, List.of())))
                .isInstanceOf(TransferException.class);
        assertThat(checkpoint.saved).isSameAs(before);
        assertThat(checkpoint.saveCalls).isZero();
        assertThat(target.writeCalls).isZero();
        assertThat(target.store).isEqualTo(storeBefore);
    }
}
