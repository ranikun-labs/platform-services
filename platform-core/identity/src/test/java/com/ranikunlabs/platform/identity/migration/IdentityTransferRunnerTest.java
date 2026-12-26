package com.ranikunlabs.platform.identity.migration;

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
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.CheckpointStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Outcome;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID CAROL = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID DAN = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID EVE = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID FRANK = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final String ANN_EMAIL = "ann@example.test";
    private static final String BOB_EMAIL = "  Bob@Example.TEST ";
    private static final String CAROL_EMAIL = "carol@example.test";
    private static final String ANN_HASH = "$2a$SYNTHETIC-HASH-ANN";
    private static final String ANN_LOGIN = "ann-login";
    private static final String ANN_SUBJECT = "synthetic-sub-1";
    private static final long ANN_CREATED_MICROS = 1_700_000_000_123_456L;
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

    /** 계정 3개(ANN은 외부 계정 1개). 항목 수는 계정 5개 + 외부 2개 = 17개다. */
    private static Snapshot sample() {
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

    private static Snapshot withAccounts(Snapshot base, List<AccountRow> accounts, List<CredentialRow> credentials,
                                         List<ExternalRow> externals) {
        return new Snapshot(accounts, credentials, externals);
    }

    private static Snapshot replaceAccount(Snapshot base, AccountRow replacement) {
        List<AccountRow> accounts = base.accounts().stream()
                .map(a -> a.id().equals(replacement.id()) ? replacement : a).toList();
        return withAccounts(base, accounts, base.credentials(), base.externals());
    }

    private static MemoryTarget newTarget() {
        return new MemoryTarget();
    }

    private static IdentityTransferRunner runner(Snapshot source, MemoryTarget target, MemoryCheckpoint checkpoint) {
        return new IdentityTransferRunner(KEYER, new MemorySource(source), target, checkpoint);
    }

    private static Map<String, MigratedItem> cleanRunStore(Snapshot source) {
        MemoryTarget clean = newTarget();
        runner(source, clean, new MemoryCheckpoint()).run(Options.write(VERSION));
        return clean.store;
    }

    @Test
    void t1_dryRunNeverCallsWriteOrDeleteOrCheckpointSave() {
        MemoryTarget target = newTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        RunResult result = runner(sample(), target, checkpoint).run(Options.dryRun(VERSION));

        assertThat(target.writeCalls).isZero();
        assertThat(target.deleteCalls).isZero();
        assertThat(checkpoint.saveCalls).isZero();
        assertThat(target.store).isEmpty();
        assertThat(result.report().dryRun()).isTrue();
        assertThat(result.report().count(Outcome.WOULD_WRITE)).isEqualTo(3);
        assertThat(result.createdItems()).isEmpty();
    }

    @Test
    void t2_forwardThenReverseRestoresEachAccount() {
        MemoryTarget target = newTarget();
        runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION));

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
        MemoryTarget target = newTarget();
        runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION));

        Map<String, Object> reversedWithAux = accountCreatedMicros(target);
        assertThat(reversedWithAux).containsEntry(ANN.toString(), ANN_CREATED_MICROS);

        MigratedItem profile = target.get(Table.IDENTITY, "ACCT#" + ANN, "PROFILE").orElseThrow();
        target.store.put(key(profile), profile.without("createdAtMicros"));
        Map<String, Object> reversedWithoutAux = accountCreatedMicros(target);
        assertThat(reversedWithoutAux).containsEntry(ANN.toString(), 1_700_000_000_000_000L);
    }

    @Test
    void t5_enumBoundariesAreRejectedWithoutWriting() {
        UUID withdrawn = DAN;
        UUID badProvider = EVE;
        UUID unknownDevAi = FRANK;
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
        Snapshot source = withAccounts(base, accounts, credentials, externals);

        MemoryTarget target = newTarget();
        RunResult result = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));

        assertThat(outcomeOf(result, withdrawn)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(result, withdrawn)).contains("UNKNOWN_ENUM");
        assertThat(outcomeOf(result, badProvider)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(result, badProvider)).contains("UNKNOWN_ENUM");
        assertThat(outcomeOf(result, unknownDevAi)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(result, unknownDevAi)).contains("UNKNOWN_ENUM");
        assertThat(target.store.keySet().stream().noneMatch(k -> k.contains(withdrawn.toString())
                || k.contains(badProvider.toString()) || k.contains(unknownDevAi.toString()))).isTrue();
        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
    }

    @Test
    void t7_rerunIsIdempotentAndPresentItemsAreNeverOverwritten() {
        Snapshot source = sample();
        MemoryTarget target = newTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));
        Map<String, MigratedItem> firstStore = new LinkedHashMap<>(target.store);
        int firstWrites = target.writeCalls;

        RunResult second = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));

        assertThat(target.writeCalls).isEqualTo(firstWrites);
        assertThat(second.report().count(Outcome.ALREADY_LOADED)).isEqualTo(3);
        assertThat(target.store).isEqualTo(firstStore);
        assertThat(target.store).hasSize(17);
    }

    @Test
    void t7_differentValueIsMismatchAndNeverRewritten() {
        Snapshot source = sample();
        MemoryTarget target = newTarget();
        runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        MigratedItem runtimeChanged = bobStatus.with("version", 9L);
        target.store.put(key(bobStatus), runtimeChanged);
        int writesBefore = target.writeCalls;

        RunResult result = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));

        assertThat(outcomeOf(result, BOB)).isEqualTo(Outcome.MISMATCH);
        assertThat(target.writeCalls).isEqualTo(writesBefore);
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).contains(runtimeChanged);
    }

    @Test
    void t7_revokedSourceIsRejectedAndSourceOnlyRevocationIsBlocked() {
        MemoryTarget fresh = newTarget();
        runner(sample(), fresh, new MemoryCheckpoint()).run(Options.write(VERSION));
        int writesAfterFirst = fresh.writeCalls;
        Snapshot revokedBob = replaceAccount(sample(),
                new AccountRow(BOB, "INACTIVE", BOB_EMAIL, 1_700_000_200_999_999L, 1_700_000_200_000_000L, 1L, "REVOKED"));

        RunResult blocked = runner(revokedBob, fresh, new MemoryCheckpoint()).run(Options.write(VERSION));

        assertThat(outcomeOf(blocked, BOB)).isEqualTo(Outcome.BLOCKED);
        assertThat(fresh.writeCalls).isEqualTo(writesAfterFirst);
        assertThat(fresh.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow().attribute("devAiAccess"))
                .isEqualTo("GRANTED");

        MemoryTarget empty = newTarget();
        RunResult rejected = runner(revokedBob, empty, new MemoryCheckpoint()).run(Options.write(VERSION));

        assertThat(outcomeOf(rejected, BOB)).isEqualTo(Outcome.REJECTED);
        assertThat(reasonsOf(rejected, BOB)).containsExactly("REVOCATION_UNMAPPED");
        assertThat(empty.store.keySet().stream().noneMatch(k -> k.contains(BOB.toString()))).isTrue();
        assertThat(empty.store.values().stream().noneMatch(i -> "GRANTED".equals(i.attribute("devAiAccess")))).isTrue();
    }

    @Test
    void t8_resumeAfterMidBatchWriteFailureMatchesCleanRun() {
        Snapshot source = sample();
        MemoryTarget target = newTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;

        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION)))
                .isInstanceOf(TransferException.class);
        assertThat(target.get(Table.ACCOUNT_STATUS, BOB.toString(), null)).isEmpty();
        assertThat(target.store.keySet().stream().noneMatch(k -> k.contains(BOB.toString()))).isTrue();
        assertThat(checkpoint.saved.lastAccountId()).isEqualTo(ANN.toString());
        assertThat(checkpoint.saved.processed()).isEqualTo(1L);

        target.failWriteAt = -1;
        RunResult resumed = runner(source, target, checkpoint).run(Options.write(VERSION));

        assertThat(resumed.report().resumed()).isTrue();
        assertThat(resumed.report().processed()).isEqualTo(3L);
        assertThat(target.store).isEqualTo(cleanRunStore(source));
    }

    @Test
    void t8_checkpointSaveFailureAfterWriteLeadsToSameResult() {
        Snapshot source = sample();
        MemoryTarget target = newTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.failSaveAt = 1;

        assertThatThrownBy(() -> runner(source, target, checkpoint).run(Options.write(VERSION)))
                .isInstanceOf(TransferException.class)
                .hasMessageNotContaining(ANN_EMAIL);
        assertThat(checkpoint.saved).isNull();
        assertThat(target.store).isNotEmpty();

        checkpoint.failSaveAt = -1;
        int writesBeforeRerun = target.writeCalls;
        RunResult rerun = runner(source, target, checkpoint).run(Options.write(VERSION));

        assertThat(outcomeOf(rerun, ANN)).isEqualTo(Outcome.ALREADY_LOADED);
        assertThat(target.writeCalls - writesBeforeRerun).isEqualTo(2);
        assertThat(target.store).isEqualTo(cleanRunStore(source));
    }

    @Test
    void checkpointFromAnotherToolVersionRefusesResume() {
        MemoryTarget target = newTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        checkpoint.saved = new Checkpoint(ANN.toString(), 1L, "identity-transfer-runner/0");

        assertThatThrownBy(() -> runner(sample(), target, checkpoint).run(Options.write(VERSION)))
                .isInstanceOf(TransferException.class);
        assertThat(target.writeCalls).isZero();
    }

    @Test
    void t10_countRuleHoldsAfterWrite() {
        MemoryTarget target = newTarget();
        RunResult result = runner(sample(), target, new MemoryCheckpoint()).run(Options.write(VERSION));

        long identity = target.store.values().stream().filter(i -> i.table() == Table.IDENTITY).count();
        long status = target.store.values().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS).count();
        assertThat(identity).isEqualTo(4L * 3 + 2L * 1);
        assertThat(status).isEqualTo(3L);
        assertThat(result.report().count(Outcome.WRITTEN)).isEqualTo(3);
    }

    @Test
    void t9_reportsCheckpointsAndErrorsDoNotLeakPersonalValues() {
        MemoryTarget target = newTarget();
        MemoryCheckpoint checkpoint = new MemoryCheckpoint();
        target.failWriteAt = 2;
        List<String> outputs = new ArrayList<>();
        try {
            runner(sample(), target, checkpoint).run(Options.write(VERSION));
        } catch (TransferException e) {
            outputs.add(e.getMessage());
        }
        target.failWriteAt = -1;
        RunResult result = runner(sample(), target, checkpoint).run(Options.write(VERSION));
        outputs.add(result.report().toString());
        outputs.add(result.createdItems().toString());
        outputs.add(String.valueOf(checkpoint.saved));
        outputs.add(new IdentityTransferRunner.RollbackReport(false, 1, 0, 0, 0).toString());

        String all = String.join("\n", outputs);
        for (String forbidden : List.of(ANN_EMAIL, "bob@example.test", CAROL_EMAIL, ANN_HASH, ANN_LOGIN,
                "bob-login", "carol-login", ANN_SUBJECT, "SYNTHETIC-HASH")) {
            assertThat(all).doesNotContain(forbidden);
        }
    }

    @Test
    void t11_rollbackDeletesOnlyUnchangedCreatedItemsAndKeepsRuntimeAndRevocationMarks() {
        Snapshot source = sample();
        MemoryTarget target = newTarget();
        RunResult run = runner(source, target, new MemoryCheckpoint()).run(Options.write(VERSION));
        MigratedItem bobStatus = target.get(Table.ACCOUNT_STATUS, BOB.toString(), null).orElseThrow();
        target.store.put(key(bobStatus), bobStatus.with("version", 5L));
        MigratedItem carolStatus = target.get(Table.ACCOUNT_STATUS, CAROL.toString(), null).orElseThrow();
        target.store.put(key(carolStatus), carolStatus.with("revokedAfter", 1_700_000_400L));

        IdentityTransferRunner.RollbackReport dry = runner(source, target, new MemoryCheckpoint())
                .rollback(run.createdItems(), false);
        assertThat(dry.targeted()).isEqualTo(15);
        assertThat(target.deleteCalls).isZero();

        IdentityTransferRunner.RollbackReport applied = runner(source, target, new MemoryCheckpoint())
                .rollback(run.createdItems(), true);

        assertThat(applied.targeted()).isEqualTo(15);
        assertThat(applied.skippedRuntimeChanged()).isEqualTo(1);
        assertThat(applied.skippedRevocationMarked()).isEqualTo(1);
        // 되돌리기 뒤 남은 것은 런타임 변경 항목과 회수 표식 항목뿐이며, 둘 다 그대로다.
        assertThat(target.store.values()).containsExactlyInAnyOrder(bobStatus.with("version", 5L),
                carolStatus.with("revokedAfter", 1_700_000_400L));
    }

    @Test
    void rejectsRevocationWhenConverterOutputHasNoRevocationFields() {
        assertThat(IdentityTransferRunner.revocationComplete(List.of(
                new MigratedItem(Table.ACCOUNT_STATUS, ANN.toString(), null, java.util.Map.of("devAiAccess", "REVOKED")))))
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

    private static String key(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
    }

    /** 원천 메모리 구현. 계정 UUID 문자열 순서로 읽는다. */
    static final class MemorySource implements Source {
        private final Snapshot all;

        MemorySource(Snapshot all) {
            this.all = all;
        }

        @Override
        public Snapshot readPage(String afterAccountId, int limit) {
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

    /** 대상 메모리 구현. 묶음 쓰기는 전부 아니면 전무다. */
    static final class MemoryTarget implements Target {
        final Map<String, MigratedItem> store = new LinkedHashMap<>();
        int writeCalls;
        int deleteCalls;
        int failWriteAt = -1;

        @Override
        public Optional<MigratedItem> get(Table table, String pk, String sk) {
            return Optional.ofNullable(store.get(table + "|" + pk + "|" + sk));
        }

        @Override
        public void writeAllIfAbsent(List<MigratedItem> items) {
            writeCalls++;
            if (writeCalls == failWriteAt) {
                throw new IllegalStateException("injected write failure");
            }
            for (MigratedItem item : items) {
                if (store.containsKey(key(item))) {
                    throw new IllegalStateException("conditional check failed");
                }
            }
            for (MigratedItem item : items) {
                store.put(key(item), item);
            }
        }

        @Override
        public boolean deleteIfEquals(MigratedItem expected) {
            deleteCalls++;
            MigratedItem current = store.get(key(expected));
            if (current != null && current.equals(expected)) {
                store.remove(key(expected));
                return true;
            }
            return false;
        }
    }

    static final class MemoryCheckpoint implements CheckpointStore {
        Checkpoint saved;
        int saveCalls;
        int failSaveAt = -1;

        @Override
        public Optional<Checkpoint> load() {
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
    }
}
