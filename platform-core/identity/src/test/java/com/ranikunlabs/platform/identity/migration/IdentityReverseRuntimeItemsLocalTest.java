package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.persistence.IdentityDatabaseSchema;
import com.ranikunlabs.platform.identity.migration.IdentityItemKind.Disposition;
import com.ranikunlabs.platform.identity.migration.FinanceEntitlement.RevocationList;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Code;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Issue;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ExistingRows;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.Loss;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.Outcome;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.ReverseResult;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.RevocationMarkers;
import com.ranikunlabs.platform.identity.migration.IdentityReverseItemConverter.Target;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 런타임 어댑터가 쓴 항목을 그대로 역변환하는 시험(RPL-562). DynamoDB Local과 Testcontainers PostgreSQL만 쓴다.
 * 되돌린 행이 실제 Identity 스키마에 들어가는지, 차단·회수가 되돌린 뒤에도 유지되는지 본다. 데이터는 모두 합성이다.
 */
class IdentityReverseRuntimeItemsLocalTest {

    private static final int LATEST = IdentityReverseItemConverter.LATEST_SCHEMA_VERSION;
    private static RuntimeItemsFixture runtime;
    private static PostgreSQLContainer<?> postgres;

    @BeforeAll
    static void start() throws Exception {
        runtime = new RuntimeItemsFixture();
        postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        flyway().migrate();
    }

    @AfterAll
    static void stop() throws Exception {
        if (runtime != null) {
            runtime.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void clean() throws SQLException {
        runtime.reset();
        execute("TRUNCATE platform_accounts CASCADE");
    }

    // ---- 되돌림 ----------------------------------------------------------------------

    @Test
    void 런타임이_쓰는_모든_종류의_항목이_있어도_계정을_되돌려_실제_스키마에_넣을_수_있다() throws Exception {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        runtime.grant(ann);
        runtime.useSessions(ann, "ann");
        runtime.useTransientStores(ann);
        UUID pending = runtime.signUp("pending", "pending@example.test");
        UUID google = runtime.googleSignUp("synthetic-subject", "goo@gmail.com");
        UUID blocked = runtime.signUpVerified("blocked", "blocked@example.test");
        runtime.block(blocked);
        UUID revoked = runtime.signUpVerified("revoked", "revoked@example.test");
        runtime.grant(revoked);
        runtime.markRevokePending(revoked);
        runtime.revoke(revoked);
        List<MigratedItem> items = new ArrayList<>(runtime.dump());
        // 이 저장소의 지금 코드가 쓰지 않는 종류는 키 모양만 만든다.
        items.add(new MigratedItem(Table.IDENTITY, "GRANT_PENDING#" + ann, "GRANT", Map.of()));
        items.add(new MigratedItem(Table.IDENTITY, "EMAIL#synthetic-index", "CODESENDS",
                Map.of("windowStart", RuntimeItemsFixture.NOW, "attemptCount", 1L)));
        // Finance 자격은 이전 도구만 쓴다. DynamoDB 저장소의 Finance 가입은 아직 없다.
        items.add(new MigratedItem(Table.IDENTITY, "ACCT#" + ann, "ENT#FINANCE_HARNESS", Map.of("state", "GRANTED",
                "grantedAt", 1_700_000_000L, "grantedAtMicros", 1_700_000_000_123_456L, "source", "finance-reference")));

        ReverseResult result = reverse(items);

        assertThat(result.issues()).isEmpty();
        // 가입이 자격을 주는지는 가입 정책이 정한다. 여기서는 런타임이 쓴 값 그대로 되돌아오는지만 본다.
        assertThat(statusAndAccess(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                ann, "ACTIVE/GRANTED", pending, "INACTIVE/null", google, "ACTIVE/" + runtime.devAiAccess(google),
                blocked, "SUSPENDED/" + runtime.devAiAccess(blocked), revoked, "ACTIVE/REVOKED"));
        assertThat(result.snapshot().credentials()).extracting(CredentialRow::accountId)
                .containsExactlyInAnyOrder(ann, pending, blocked, revoked);
        assertThat(result.snapshot().externals()).extracting(ExternalRow::accountId, ExternalRow::provider)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(google, "google"),
                        org.assertj.core.groups.Tuple.tuple(ann, "finance-reference"));

        // 종류별 건수의 합은 입력 수와 같다. 모든 되돌림·버림 종류가 나왔다.
        assertThat(result.kinds().values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(items.size());
        assertThat(result.kinds().keySet()).containsExactlyInAnyOrderElementsOf(Arrays.stream(IdentityItemKind.values())
                .filter(kind -> kind.disposition() != Disposition.STOP).toList());
        assertThat(result.losses()).containsExactlyInAnyOrderEntriesOf(Map.of(
                Loss.EMAIL_VERIFIED_AT, 4, Loss.EMAIL_PENDING_EXPIRES_AT, 4, Loss.REVOKED_AFTER, 1,
                Loss.MCP_REVOKED_AFTER, 2, Loss.CREDENTIAL_TIMESTAMPS, 4, Loss.EXTERNAL_COLUMNS, 2));

        insert(result.snapshot());
        assertThat(readBack()).containsExactlyInAnyOrderElementsOf(result.snapshot().accounts());
        assertThat(count("password_credentials")).isEqualTo(4);
        assertThat(count("external_identities")).isEqualTo(2);
    }

    @Test
    void 인증_전에_이메일이_Google_가입으로_넘어간_계정은_INACTIVE로_되돌린다() throws Exception {
        UUID stale = runtime.signUp("stale", "shared@gmail.com");
        UUID google = runtime.googleSignUp("synthetic-subject", "shared@gmail.com");

        ReverseResult result = reverse(runtime.dump());

        assertThat(result.issues()).isEmpty();
        assertThat(statusAndAccess(result)).containsExactlyInAnyOrderEntriesOf(
                Map.of(stale, "INACTIVE/null", google, "ACTIVE/" + runtime.devAiAccess(google)));
        assertThat(result.losses()).containsEntry(Loss.EMAIL_TAKEN_OVER, 1);
        insert(result.snapshot());
    }

    @Test
    void 결과에는_이메일과_로그인ID와_토큰과_해시와_subject가_없다() throws Exception {
        UUID ann = runtime.signUpVerified("ann-login", "ann@example.test");
        runtime.grant(ann);
        runtime.useSessions(ann, "ann-login");
        runtime.googleSignUp("synthetic-subject", "goo@gmail.com");

        assertThat(reverse(runtime.dump()).toString()).doesNotContain("ann-login").doesNotContain("@")
                .doesNotContain("synthetic-").doesNotContain("$2a$").doesNotContainPattern("[0-9a-f]{64}");
    }

    // ---- 전체 중단 -------------------------------------------------------------------

    @Test
    void 끝나지_않은_회수가_있으면_아무_계정도_되돌리지_않고_사유와_건수만_보고한다() {
        UUID granted = runtime.signUpVerified("granted", "granted@example.test");
        runtime.grant(granted);
        runtime.markRevokePending(granted);
        runtime.signUpVerified("other", "other@example.test");
        assertThat(runtime.dynamoAllowsDevAi(granted)).isFalse();

        ReverseResult result = reverse(runtime.dump());

        assertThat(result.passed()).isFalse();
        assertThat(result.snapshot()).isEqualTo(new Snapshot(List.of(), List.of(), List.of()));
        assertThat(result.issues()).containsExactly(Issue.of(Code.REVOKE_NOT_FINISHED, "REVOKE_PENDING#"));
        assertThat(result.kinds()).containsEntry(IdentityItemKind.REVOKE_PENDING_OPEN, 1);
        assertThat(result.toString()).doesNotContain(granted.toString());
    }

    @ParameterizedTest
    @CsvSource({"NEWKIND#1,OWNER", "ACCT#1,NEWKIND", "GSESS#1,NEWKIND", "nokind,OWNER", "RT#1,OWNER"})
    void 모르는_종류가_있으면_아무_계정도_되돌리지_않는다(String pk, String sk) {
        runtime.signUpVerified("ann", "ann@example.test");
        List<MigratedItem> items = new ArrayList<>(runtime.dump());
        items.add(new MigratedItem(Table.IDENTITY, pk, sk, Map.of()));

        ReverseResult result = reverse(items);

        assertThat(result.passed()).isFalse();
        assertThat(result.snapshot().accounts()).isEmpty();
        assertThat(result.kinds()).containsEntry(IdentityItemKind.UNKNOWN, 1);
    }

    // ---- 계정 단위 거부 --------------------------------------------------------------

    /**
     * 되돌리기 전 판정과 되돌린 뒤 판정을 같은 발급 시각으로 비교한다. 되돌린 뒤 판정은 Aurora 행과 account_status 테이블의
     * 마커를 함께 본다. 마커는 방식에 따라 그대로 두거나(보존) 현재 시각 + 허용 오차로 올린다(상향).
     */
    @ParameterizedTest
    @EnumSource(RevocationMarkers.class)
    void DynamoDB가_거부하는_계정은_되돌린_뒤에도_통과하지_않는다(RevocationMarkers markers) {
        // 상태와 자격의 모든 조합(없는 값과 모르는 값 포함), 상태 행이 없는 계정, 다시 부여한 계정, 정지를 푼 계정.
        List<UUID> all = new ArrayList<>();
        int number = 0;
        for (String status : new String[] {"ACTIVE", "INACTIVE", "SUSPENDED", "WITHDRAWN", "MYSTERY", null}) {
            for (String access : new String[] {"GRANTED", "REVOKED", "MYSTERY", null}) {
                UUID id = runtime.signUpVerified("user" + ++number, "user" + number + "@example.test");
                runtime.overwriteStatus(id, status, access);
                all.add(id);
            }
        }
        UUID noRow = runtime.signUpVerified("norow", "norow@example.test");
        runtime.deleteStatus(noRow);
        UUID regranted = regranted("regranted");
        UUID unblocked = unblocked("unblocked");
        all.addAll(List.of(noRow, regranted, unblocked));
        List<MigratedItem> items = runtime.dump();

        ReverseResult result = reverse(items, new Target(LATEST, markers, new ExistingRows.ConfirmedEmpty()));

        assertThat(result.issues()).contains(Issue.of(Code.MISSING_ITEM, "account-status", noRow.toString()));
        long marker = RuntimeItemsFixture.NOW + 10;
        // 마커 이전, 마커와 같은 시각, 마커 이후에 발급한 경우.
        for (long issuedAt : new long[] {RuntimeItemsFixture.NOW, marker, marker + 1}) {
            List<UUID> before = all.stream().filter(id -> runtime.dynamoAllowsDevAi(id, issuedAt)).toList();
            List<UUID> after = result.snapshot().accounts().stream()
                    .filter(a -> "ACTIVE".equals(a.status()) && "GRANTED".equals(a.devAiAccess())
                            && issuedAt > markerAfterRollback(items, a.id(), markers, marker))
                    .map(AccountRow::id).toList();
            assertThat(before).hasSize(issuedAt > marker ? 3 : 1);
            assertThat(before).containsAll(after);
            if (issuedAt > marker) {
                assertThat(after).hasSize(markers == RevocationMarkers.NOT_CONFIRMED ? 1 : 3);
            }
        }
    }

    /** 되돌린 뒤 account_status 테이블에 있을 마커. 확인되지 않은 방식은 마커가 없다고 본다. */
    private static long markerAfterRollback(List<MigratedItem> items, UUID id, RevocationMarkers markers, long raised) {
        MigratedItem row = items.stream().filter(i -> i.table() == Table.ACCOUNT_STATUS && i.pk().equals(id.toString()))
                .findFirst().orElseThrow();
        long kept = Math.max(row.has("revokedAfter") ? (Long) row.attribute("revokedAfter") : 0L,
                row.has("mcpRevokedAfter") ? (Long) row.attribute("mcpRevokedAfter") : 0L);
        return switch (markers) {
            case EXISTING_TABLE_PRESERVED -> kept;
            case NEW_TABLE_MARKERS_RAISED -> Math.max(kept, raised);
            case NOT_CONFIRMED -> 0L;
        };
    }

    private static UUID regranted(String loginId) {
        UUID id = runtime.signUpVerified(loginId, loginId + "@example.test");
        runtime.grant(id);
        runtime.revoke(id);
        runtime.regrant(id);
        return id;
    }

    private static UUID unblocked(String loginId) {
        UUID id = runtime.signUpVerified(loginId, loginId + "@example.test");
        runtime.grant(id);
        runtime.block(id);
        runtime.unblock(id);
        return id;
    }

    @ParameterizedTest
    @EnumSource(RevocationMarkers.class)
    void 다시_부여한_계정과_정지를_푼_계정은_마커를_지킨다고_확인됐을_때만_되돌린다(RevocationMarkers markers) {
        UUID regranted = regranted("regranted");
        UUID unblocked = unblocked("unblocked");

        ReverseResult result = reverse(runtime.dump(), new Target(LATEST, markers, new ExistingRows.ConfirmedEmpty()));

        if (markers == RevocationMarkers.NOT_CONFIRMED) {
            assertThat(result.snapshot().accounts()).isEmpty();
            assertThat(result.issues()).containsExactlyInAnyOrder(
                    Issue.of(Code.REVOCATION_NOT_PRESERVED, "mcpRevokedAfter", regranted.toString()),
                    Issue.of(Code.REVOCATION_NOT_PRESERVED, "revokedAfter", unblocked.toString()),
                    Issue.of(Code.REVOCATION_NOT_PRESERVED, "mcpRevokedAfter", unblocked.toString()));
            return;
        }
        assertThat(result.issues()).isEmpty();
        assertThat(statusAndAccess(result)).containsExactlyInAnyOrderEntriesOf(
                Map.of(regranted, "ACTIVE/GRANTED", unblocked, "ACTIVE/GRANTED"));
        assertThat(result.losses()).containsEntry(Loss.REVOKED_AFTER, 1).containsEntry(Loss.MCP_REVOKED_AFTER, 2);
    }

    /** 마커가 없는 계정뿐이거나 계정이 하나도 없어도, 확인하지 못한 실행은 성공으로 끝나지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 마커_처리_방식을_확인하지_못하면_문제가_없어도_성공이_아니다(boolean withAccount) {
        if (withAccount) {
            runtime.signUpVerified("ann", "ann@example.test");
        }

        ReverseResult result = reverse(runtime.dump(), emptyTarget(LATEST));

        assertThat(result.issues()).isEmpty();
        assertThat(result.snapshot().accounts()).hasSize(withAccount ? 1 : 0);
        assertThat(result.passed()).isFalse();
        assertThat(result.outcome()).isEqualTo(Outcome.PRECHECK_ONLY);
    }

    @ParameterizedTest
    @EnumSource(RevocationMarkers.class)
    void 문제가_있으면_마커_확인_여부와_상관없이_실패다(RevocationMarkers markers) {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        List<MigratedItem> noCredential = runtime.dump().stream().filter(i -> !"CRED#PASSWORD".equals(i.sk())).toList();
        Target target = new Target(LATEST, markers, new ExistingRows.ConfirmedEmpty());

        ReverseResult result = reverse(noCredential, target);

        assertThat(result.issues()).contains(Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", ann.toString()));
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.passed()).isFalse();
        assertThat(reverse(runtime.dump(), target).outcome())
                .isEqualTo(markers == RevocationMarkers.NOT_CONFIRMED ? Outcome.PRECHECK_ONLY : Outcome.PASSED);
    }

    @Test
    void 자격과_로그인_잠금이_함께_빠진_이메일_가입은_Google_전용으로_보지_않는다() {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        UUID google = runtime.googleSignUp("synthetic-subject", "goo@gmail.com");
        // 이메일 가입 계정에 Google 연결이 있는 모양을 만들고, 자격과 로그인 ID 잠금을 함께 뺀다.
        List<MigratedItem> items = new ArrayList<>(runtime.dump().stream()
                .filter(i -> !"CRED#PASSWORD".equals(i.sk()) && !i.pk().startsWith("LOGIN#")).toList());
        items.add(new MigratedItem(Table.IDENTITY, "EXT#GOOGLE#linked", "OWNER",
                Map.of("accountId", ann.toString(), "createdAt", RuntimeItemsFixture.NOW)));
        items.add(new MigratedItem(Table.IDENTITY, "ACCT#" + ann, "EXT#GOOGLE#linked",
                Map.of("linkedAt", RuntimeItemsFixture.NOW)));

        ReverseResult result = reverse(items);

        assertThat(result.issues()).contains(Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", ann.toString()));
        assertThat(statusAndAccess(result)).containsOnlyKeys(google);
    }

    @Test
    void 비밀번호_자격이_빠진_계정과_모르는_속성이_있는_계정은_되돌리지_않는다() {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        List<MigratedItem> items = runtime.dump();

        List<MigratedItem> noCredential = items.stream().filter(i -> !"CRED#PASSWORD".equals(i.sk())).toList();
        assertRefused(reverse(noCredential), Issue.of(Code.MISSING_ITEM, "CRED#PASSWORD", ann.toString()));

        List<MigratedItem> newAttribute = change(items, i -> i.table() == Table.ACCOUNT_STATUS, "newFlag", "x");
        assertRefused(reverse(newAttribute), Issue.of(Code.UNKNOWN_ATTRIBUTE, "ACCOUNT_STATUS", ann.toString()));

        List<MigratedItem> newLayout = change(items, i -> "PROFILE".equals(i.sk()), "schemaVersion", 2L);
        assertRefused(reverse(newLayout), Issue.of(Code.INVALID_VALUE, "schemaVersion", ann.toString()));
    }

    @Test
    void 버리는_종류라도_주인_계정이_없으면_입력이_덜_온_것으로_보고_실패한다() {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        List<MigratedItem> onlyLeftovers = runtime.dump().stream()
                .filter(i -> IdentityItemKind.of(i) == IdentityItemKind.AUDIT).toList();

        ReverseResult result = reverse(onlyLeftovers);

        assertThat(onlyLeftovers).isNotEmpty();
        assertThat(result.issues()).contains(Issue.of(Code.ORPHAN_REFERENCE, "AUDIT", ann.toString()));
    }

    // ---- 대상 스키마 -----------------------------------------------------------------

    @Test
    void 대상_스키마에_담을_열이_없는_차단과_회수는_실패다() {
        UUID blocked = runtime.signUpVerified("blocked", "blocked@example.test");
        runtime.overwriteStatus(blocked, "SUSPENDED", null);
        UUID revoked = runtime.signUpVerified("revoked", "revoked@example.test");
        runtime.grant(revoked);
        runtime.revoke(revoked);
        List<MigratedItem> items = runtime.dump();

        ReverseResult beforeV4 = reverse(items, emptyTarget(3));
        assertThat(beforeV4.snapshot().accounts()).isEmpty();
        assertThat(beforeV4.issues()).contains(
                Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "accountStatus", blocked.toString()),
                Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "devAiAccess", revoked.toString()));

        ReverseResult beforeV5 = reverse(items, emptyTarget(4));
        assertThat(beforeV5.issues()).containsExactly(
                Issue.of(Code.TARGET_SCHEMA_UNSUPPORTED, "devAiAccess", revoked.toString()));
        assertThat(statusAndAccess(beforeV5)).containsOnlyKeys(blocked);

        assertThat(reverse(items, new Target(5, RevocationMarkers.EXISTING_TABLE_PRESERVED, new ExistingRows.ConfirmedEmpty()))
                .passed()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, LATEST_PLUS_ONE})
    void 모르는_스키마_버전은_받지_않는다(int version) {
        assertThatThrownBy(() -> emptyTarget(version)).isInstanceOf(IllegalArgumentException.class);
    }

    private static final int LATEST_PLUS_ONE = IdentityReverseItemConverter.LATEST_SCHEMA_VERSION + 1;

    @Test
    void 변환기가_아는_마지막_버전은_저장소의_마지막_마이그레이션과_같다() {
        assertThat(flyway().info().current().getVersion().getVersion()).isEqualTo(Integer.toString(LATEST));
    }

    // ---- 이미 있는 비밀번호 행 -------------------------------------------------------

    /** 기존 행의 재발급 번호는 2다. 변환기의 판정이 실제 트리거의 결과와 같아야 한다. */
    @ParameterizedTest
    @CsvSource({"true,1,false", "true,2,true", "true,3,true", "true,4,true",
            "false,1,false", "false,2,false", "false,3,true", "false,4,true"})
    void 기존_비밀번호_행을_같은_번호로_맞출_수_없으면_실패다(boolean samePassword, long revision, boolean reachable)
            throws Exception {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        List<MigratedItem> items = change(runtime.dump(), i -> "CRED#PASSWORD".equals(i.sk()), "credentialRevision", revision);
        Snapshot restored = reverse(items).snapshot();
        String hash = restored.credentials().get(0).passwordHash();
        CredentialRow existing = new CredentialRow(ann, "ann", samePassword ? hash : "$2a$SYNTHETIC-OLD", 2L);

        ReverseResult result = reverse(items, existing(Set.of(ann), List.of(existing)));

        assertThat(result.passed()).isEqualTo(reachable);
        if (!reachable) {
            assertRefused(result, Issue.of(Code.CREDENTIAL_REVISION_CONFLICT, "credentialRevision", ann.toString()));
        }
        // 실제 트리거: 비밀번호를 먼저, 번호를 다음 UPDATE로 바꾼다.
        insert(new Snapshot(restored.accounts(), List.of(existing), List.of()));
        assertThat(updateInTwoSteps(ann, hash, revision)).isEqualTo(reachable);
    }

    @Test
    void 자격이_없는_계정인데_기존_비밀번호_행이_있으면_실패다() {
        UUID google = runtime.googleSignUp("synthetic-subject", "goo@gmail.com");
        CredentialRow leftover = new CredentialRow(google, "old", "$2a$SYNTHETIC-OLD", 1L);

        assertRefused(reverse(runtime.dump(), existing(Set.of(google), List.of(leftover))),
                Issue.of(Code.TARGET_CREDENTIAL_CONFLICT, "password_credentials", google.toString()));
        assertThat(reverse(runtime.dump(), existing(Set.of(google), List.of())).passed()).isTrue();
    }

    @Test
    void 입력에_없는_기존_계정은_건수로_보고하고_실패로_끝낸다() {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        UUID onlyInTarget = UUID.randomUUID();

        ReverseResult result = reverse(runtime.dump(), existing(Set.of(ann, onlyInTarget, UUID.randomUUID()), List.of()));

        assertThat(result.passed()).isFalse();
        assertThat(result.targetOnlyAccounts()).isEqualTo(2);
        assertThat(result.issues()).containsExactly(Issue.of(Code.TARGET_ONLY_ACCOUNT, "platform_accounts"));
        assertThat(result.toString()).doesNotContain(onlyInTarget.toString());
    }

    @Test
    void 대상의_상태를_빠뜨리거나_덜_넘기면_받지_않는다() {
        CredentialRow row = new CredentialRow(UUID.randomUUID(), "ann", "synthetic", 1L);
        assertThatThrownBy(() -> new Target(LATEST, null, new ExistingRows.ConfirmedEmpty()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Target(LATEST, RevocationMarkers.EXISTING_TABLE_PRESERVED, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ExistingRows.AllRows(Set.of(), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExistingRows.AllRows(Set.of(UUID.randomUUID()), List.of(row), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 비밀번호와_번호를_한_UPDATE로_바꾸면_번호가_기존_더하기_1이_되어_어긋날_수_있다() throws Exception {
        UUID ann = runtime.signUpVerified("ann", "ann@example.test");
        Snapshot restored = reverse(runtime.dump()).snapshot();
        insert(new Snapshot(restored.accounts(), List.of(new CredentialRow(ann, "ann", "$2a$SYNTHETIC-OLD", 2L)), List.of()));

        execute("UPDATE password_credentials SET password_hash = 'synthetic-new', credential_revision = 9");

        assertThat(revisionOf(ann)).isEqualTo(3L);
    }

    // ---- 도우미 ----------------------------------------------------------------------

    private static ReverseResult reverse(List<MigratedItem> items) {
        return reverse(items, emptyTarget(LATEST));
    }

    /** 가장 엄격한 방식(마커 확인 안 됨)을 기본으로 시험한다. */
    private static Target emptyTarget(int version) {
        return new Target(version, RevocationMarkers.NOT_CONFIRMED, new ExistingRows.ConfirmedEmpty());
    }

    private static Target existing(Set<UUID> accounts, List<CredentialRow> credentials) {
        return new Target(LATEST, RevocationMarkers.EXISTING_TABLE_PRESERVED, new ExistingRows.AllRows(accounts, credentials, List.of()));
    }

    private static ReverseResult reverse(List<MigratedItem> items, Target target) {
        return new IdentityReverseItemConverter().reverse(items, target, new RevocationList.Confirmed(List.of()));
    }

    private static void assertRefused(ReverseResult result, Issue expected) {
        assertThat(result.passed()).isFalse();
        assertThat(result.issues()).contains(expected);
        assertThat(result.snapshot().accounts()).isEmpty();
        assertThat(result.snapshot().credentials()).isEmpty();
    }

    private static List<MigratedItem> change(List<MigratedItem> items, Predicate<MigratedItem> target, String name, Object value) {
        return items.stream().map(i -> target.test(i) ? i.with(name, value) : i).toList();
    }

    private static Map<UUID, String> statusAndAccess(ReverseResult result) {
        return result.snapshot().accounts().stream()
                .collect(Collectors.toMap(AccountRow::id, a -> a.status() + "/" + a.devAiAccess()));
    }

    private static Flyway flyway() {
        return Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").schemas(IdentityDatabaseSchema.NAME)
                .defaultSchema(IdentityDatabaseSchema.NAME).createSchemas(true).load();
    }

    private static Connection connect() throws SQLException {
        Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        connection.setSchema(IdentityDatabaseSchema.NAME);
        return connection;
    }

    private static void execute(String sql, Object... parameters) throws SQLException {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        }
    }

    private static void insert(Snapshot snapshot) throws SQLException {
        for (AccountRow a : snapshot.accounts()) {
            execute("INSERT INTO platform_accounts (id, status, primary_email, created_at, updated_at, version, dev_ai_access)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                    a.id(), a.status(), a.primaryEmail(), time(a.createdAtMicros()), time(a.updatedAtMicros()), a.version(),
                    a.devAiAccess());
        }
        for (CredentialRow c : snapshot.credentials()) {
            execute("INSERT INTO password_credentials (account_id, login_id, password_hash, credential_revision,"
                    + " created_at, updated_at) VALUES (?, ?, ?, ?, now(), now())",
                    c.accountId(), c.loginId(), c.passwordHash(), c.credentialRevision());
            assertThat(revisionOf(c.accountId())).isEqualTo(c.credentialRevision());
        }
        for (ExternalRow e : snapshot.externals()) {
            execute("INSERT INTO external_identities (account_id, provider, provider_subject, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, now())",
                    e.accountId(), e.provider(), e.providerSubject(), time(e.createdAtMicros()));
        }
    }

    /** 두 번의 UPDATE 뒤 번호가 원하는 값이면 참. 트리거가 거부하거나 값이 다르면 거짓이다. */
    private static boolean updateInTwoSteps(UUID account, String hash, long revision) throws SQLException {
        execute("UPDATE password_credentials SET password_hash = ? WHERE account_id = ?", hash, account);
        try {
            execute("UPDATE password_credentials SET credential_revision = ? WHERE account_id = ?", revision, account);
        } catch (SQLException refused) {
            assertThat(refused.getMessage()).contains("credential revision cannot decrease");
            return false;
        }
        return revisionOf(account) == revision;
    }

    private static long revisionOf(UUID account) throws SQLException {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(
                "SELECT credential_revision FROM password_credentials WHERE account_id = ?")) {
            statement.setObject(1, account);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private static long count(String table) throws SQLException {
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(
                "SELECT count(*) FROM " + table); ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static List<AccountRow> readBack() throws SQLException {
        List<AccountRow> out = new ArrayList<>();
        try (Connection connection = connect(); PreparedStatement statement = connection.prepareStatement(
                "SELECT id, status, primary_email, created_at, updated_at, version, dev_ai_access FROM platform_accounts");
             ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                out.add(new AccountRow(rows.getObject(1, UUID.class), rows.getString(2), rows.getString(3),
                        micros(rows.getObject(4, OffsetDateTime.class)), micros(rows.getObject(5, OffsetDateTime.class)),
                        rows.getLong(6), rows.getString(7)));
            }
        }
        return out;
    }

    private static OffsetDateTime time(long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static long micros(OffsetDateTime time) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, time.toInstant());
    }
}
