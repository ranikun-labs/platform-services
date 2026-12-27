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
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore.RunInfo;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.SourceTotals;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Target;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Outcome;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RollbackReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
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
 * 운영 전용 이관 도구의 시험 보조 코드. identity 모듈 시험의 메모리 대상과 원천, 샘플 계정을 옮겨 왔다.
 * 원본은 identity 모듈의 IdentityTransferRunnerTest에 있다. 두 곳이 어긋나면 이 파일을 원본에 맞춘다.
 */
final class TransferTestFixtures {

    private TransferTestFixtures() {
    }

    private static final String VERSION = "identity-transfer-runner/1";
    static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    static final UUID BOB = UUID.fromString("22222222-2222-4222-8222-222222222222");
    static final UUID CAROL = UUID.fromString("33333333-3333-4333-8333-333333333333");
    static final String ANN_EMAIL = "ann@example.test";
    static final String BOB_EMAIL = "  Bob@Example.TEST ";
    static final String CAROL_EMAIL = "carol@example.test";
    static final String ANN_HASH = "$2a$SYNTHETIC-HASH-ANN";
    static final String ANN_LOGIN = "ann-login";
    static final String ANN_SUBJECT = "synthetic-sub-1";
    static final long ANN_CREATED_MICROS = 1_700_000_000_123_456L;
    static final EmailIndexKeyer KEYER = keyer();

    static EmailIndexKeyer keyer() {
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

    static IdentityTransferRunner runner(Snapshot source, MemoryTarget target, MemoryCheckpoint checkpoint) {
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

    static void seedAccount(MemoryTarget target, Map<String, MigratedItem> from, UUID id) {
        for (MigratedItem item : from.values()) {
            if (MemoryTarget.owns(item, id.toString())) {
                target.store.put(key(item), item);
            }
        }
    }

    static String runIdOf(RunResult run) {
        return String.valueOf(run.createdItems().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                .findFirst().orElseThrow().attribute("xferRunId"));
    }

    static String key(MigratedItem item) {
        return item.table() + "|" + item.pk() + "|" + item.sk();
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

        /** 조회 직후(삭제 전) 호출된다. 조회와 삭제 사이에 값이 바뀌는 경우를 흉내 낸다. */
        java.util.function.Consumer<String> afterQuery = id -> { };
        boolean failList;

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

        @Override
        public void writeAllIfAbsent(List<MigratedItem> items, List<MigratedItem> copyChecks) {
            writeCalls++;
            if (writeCalls == failWriteAt) {
                throw new IllegalStateException("injected write failure");
            }
            for (MigratedItem check : copyChecks) {
                MigratedItem now = store.get(key(check));
                if (now == null || !List.of("version", "accountStatus", "devAiAccess").stream()
                        .allMatch(a -> Objects.equals(now.attribute(a), check.attribute(a)))) {
                    throw new IdentityTransferPorts.WriteConditionFailed("copy row changed");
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
        public List<MigratedItem> scanAllItems() {
            return List.copyOf(store.values());
        }

        @Override
        public Map<String, List<MigratedItem>> scanAccountGroups() {
            scanCalls++;
            if (failQuery || scanCalls == failScanAt) {
                throw new IllegalStateException("injected scan failure");
            }
            Map<String, List<MigratedItem>> out = new java.util.TreeMap<>();
            for (MigratedItem item : store.values()) {
                if (item.table() == Table.ACCOUNT_STATUS) {
                    out.put(item.pk(), owned(item.pk()));
                }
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
        public boolean deleteAccountGroupIfUnchanged(String accountId, List<MigratedItem> expected) {
            deleteCalls++;
            if (deleteCalls == failDeleteAt) {
                throw new IllegalStateException("injected delete failure");
            }
            List<MigratedItem> current = owned(accountId);
            if (current.stream().anyMatch(IdentityTransferRunner::isRevocationMarked)) {
                return false;
            }
            if (current.size() != expected.size() || !new HashSet<>(current).equals(new HashSet<>(expected))) {
                return false;
            }
            for (MigratedItem item : expected) {
                store.remove(key(item));
            }
            return true;
        }
    }

    static final class MemoryCheckpoint implements RunStore {
        Checkpoint saved;
        int saveCalls;
        int loadCalls;
        int failSaveAt = -1;
        boolean failLoad;
        boolean failClear;
        int clearCalls;
        /** 실행 기록은 모든 인스턴스가 공유한다(실행 id는 UUID라 시험 사이에 겹치지 않는다). 지속 저장소를 흉내 낸다. */
        static final Records SHARED = new Records();
        final Records records = SHARED;
        boolean failBegin;
        /** 색인 갱신을 실패시킨다(시험용). 실행 기록은 이미 저장된 뒤다. */
        boolean failIndex;

        /** 되돌리기 점검에 넣을 첫 실행 목록. 판정이 거절하면 빈 목록이다. */
        static List<MigratedItem> storedFirstRunCopies(List<String> ids) {
            RunStore.FirstRunLookup lookup = new MemoryCheckpoint().lookupFirstRun(ids);
            return lookup.refusal() == null ? lookup.copies() : List.of();
        }

        static final class Records {
            final Map<String, RunInfo> runs = new HashMap<>();
            final Map<String, String> groups = new HashMap<>();
            final Set<String> reachedEndRuns = new HashSet<>();
            final List<String> index = new ArrayList<>();
            String lockOwner;
        }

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
            if (failIndex) {
                throw new IllegalStateException("injected index failure");
            }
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

    static MigratedItem withoutRunMarkerForTest(MigratedItem item) {
        return IdentityTransferRunner.withoutRunMarker(item);
    }
}
