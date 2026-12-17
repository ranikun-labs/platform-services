package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.OpenResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.RotationResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshTokenLifetime;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Dev AI refresh family 어댑터 시험(계약 §4, Owner D7). 메모리 DynamoDB({@link InMemoryDynamoDb})로 조건식을 실제로 평가한다.
 *
 * <p>DynamoDB Local·Docker 시험은 이 환경에 Docker 소켓이 없어 NOT_RUN이다. 이 파일은 그 대체가 아니다.
 * MCP refresh 전용 예외(RevokedChain·revokeRequested)는 적용하지 않는다. {@link #mcpOnlyRevokeFlagIsNotHonored}가 확인한다.
 */
class DynamoRefreshTokenAdapterTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "acct-status";
    private static final long T0 = 1_800_000_000L;
    private static final long DAY = 86_400L;

    private final UUID account = UUID.randomUUID();
    private MutableClock clock;
    private InMemoryDynamoDb db;
    private DynamoRefreshTokenAdapter adapter;

    private void setUp() {
        clock = new MutableClock(Instant.ofEpochSecond(T0));
        db = newDb();
        adapter = new DynamoRefreshTokenAdapter(db, IDENTITY, STATUS, clock, 0);
        db.putRaw(STATUS, statusRow(account, "ACTIVE", "GRANTED"));
    }

    private static InMemoryDynamoDb newDb() {
        return new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
    }

    private static Map<String, AttributeValue> statusRow(UUID account, String status, String devAi) {
        Map<String, AttributeValue> row = new java.util.HashMap<>();
        row.put("accountId", s(account.toString()));
        row.put("accountStatus", s(status));
        row.put("version", n(1));
        if (devAi != null) {
            row.put("devAiAccess", s(devAi));
        }
        return row;
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    private static String raw() {
        return SecureTokenGenerator.urlToken();
    }

    private static RefreshMaterial material(String raw) {
        return RefreshMaterial.fromRawToken(raw);
    }

    private static Map<String, AttributeValue> rtKey(String raw) {
        return Map.of("pk", s("RT#" + material(raw).tokenHash()), "sk", s("TOKEN"));
    }

    private static Map<String, AttributeValue> familyKey(UUID account, String familyId) {
        return Map.of("pk", s("ACCT#" + account), "sk", s("RFAM#" + familyId));
    }

    private static Map<String, AttributeValue> pendingKey(UUID account) {
        return Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"));
    }

    private String openFamily(String raw) {
        OpenResult result = adapter.open(account, material(raw));
        assertThat(result).isInstanceOf(OpenResult.Opened.class);
        return ((OpenResult.Opened) result).familyId();
    }

    private void advanceDays(double days) {
        clock.now = clock.now.plusSeconds((long) (days * DAY));
    }

    // ---- 정상·재사용 -----------------------------------------------------------------

    @Test
    void openThenRotateConsumesOldTokenAndIssuesNew() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String familyId = openFamily(r1);

        RotationResult result = adapter.rotate(material(r1), material(r2));

        assertThat(result).isInstanceOf(RotationResult.Rotated.class);
        RotationResult.Rotated rotated = (RotationResult.Rotated) result;
        assertThat(rotated.accountId()).isEqualTo(account);
        assertThat(rotated.familyId()).isEqualTo(familyId);
        // 절대 만료는 Family에 기록된 값 그대로이고 회전으로 늘지 않는다(이전 단언을 되돌린다).
        assertThat(rotated.absoluteExpiresAt())
                .isEqualTo(Long.parseLong(db.item(IDENTITY, familyKey(account, familyId)).get("absoluteExpiresAt").n()));
        assertThat(db.item(IDENTITY, rtKey(r1))).containsKey("consumedAt");
        assertThat(db.item(IDENTITY, rtKey(r2))).containsKey("familyId");
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
    }

    @Test
    void reuseOfConsumedTokenRevokesFamilyAndKillsWinnerToken() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String familyId = openFamily(r1);
        adapter.rotate(material(r1), material(r2));

        assertThat(adapter.rotate(material(r1), material(raw())))
                .isEqualTo(new RotationResult.Reused(familyId));
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).containsKey("revokedAt");
        // 승자의 새 토큰도 family 폐기로 거부된다(grace 없음).
        assertThat(adapter.rotate(material(r2), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    @Test
    void rawTokenIsNeverStored() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        openFamily(r1);
        adapter.rotate(material(r1), material(r2));

        assertThat(db.allStringValues()).doesNotContain(r1, r2);
        assertThat(material(r1).toString()).doesNotContain(r1);
    }

    @Test
    void unknownTokenIsInvalid() {
        setUp();
        assertThat(adapter.rotate(material(raw()), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    @Test
    void missingFamilyRowIsInvalidFailClosed() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.remove(IDENTITY, familyKey(account, familyId));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    @Test
    void unsupportedSchemaVersionFailsClosedWithoutRevoke() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.setAttribute(IDENTITY, rtKey(r1), "schemaVersion", n(2));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Unavailable.class);
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
    }

    @Test
    void mcpOnlyRevokeFlagIsNotHonored() {
        // MCP 전용 revokeRequested·RevokedChain 예외를 Dev AI 경로에 적용하지 않는다.
        // family가 폐기되면 같은 행에 어떤 플래그가 있어도 회전은 거부된다.
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        adapter.revokeFamily(account, familyId, "TEST");
        db.setAttribute(IDENTITY, rtKey(r1), "revokeRequested", s("true"));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    // ---- 만료(Clock 기준, TTL 무관) -------------------------------------------------------

    @Test
    void idleExpiryIsJudgedByStoredTimeNotTtl() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        // TTL 속성이 과거여도(삭제 지연 흉내) 유휴 기간 안이면 회전은 성공한다.
        db.setAttribute(IDENTITY, rtKey(r1), "ttl", n(T0 - DAY));
        advanceDays(29);
        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Rotated.class);
    }

    @Test
    void idleExpiryRejectsAfterThirtyDays() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        advanceDays(RefreshTokenLifetime.IDLE.toDays());

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    @Test
    void absoluteExpiryIsNotExtendedByRotation() {
        setUp();
        String current = raw();
        String familyId = openFamily(current);
        long absoluteAt = Long.parseLong(db.item(IDENTITY, familyKey(account, familyId)).get("absoluteExpiresAt").n());
        assertThat(absoluteAt).isEqualTo(T0 + RefreshTokenLifetime.ABSOLUTE.getSeconds());

        // 29일마다 회전하면 유휴 만료는 계속 밀리지만 절대 만료(90일)는 그대로다.
        for (int day : new int[] {29, 58, 87}) {
            clock.now = Instant.ofEpochSecond(T0 + day * DAY);
            String next = raw();
            assertThat(adapter.rotate(material(current), material(next)))
                    .as("rotation at day %d", day).isInstanceOf(RotationResult.Rotated.class);
            current = next;
        }
        assertThat(Long.parseLong(db.item(IDENTITY, familyKey(account, familyId)).get("absoluteExpiresAt").n()))
                .isEqualTo(absoluteAt);
        clock.now = Instant.ofEpochSecond(T0 + 90 * DAY);
        assertThat(adapter.rotate(material(current), material(raw()))).isInstanceOf(RotationResult.Invalid.class);
    }

    // ---- 계정·회수 조건 ------------------------------------------------------------------

    @Test
    void revokedDevAiAccessDeniesRotationAndRevokesFamily() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.putRaw(STATUS, statusRow(account, "ACTIVE", "REVOKED"));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.AccountDenied.class);
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).containsKey("revokedAt");
    }

    @Test
    void absentDevAiAccessDoesNotAllowRotationOrOpen() {
        setUp();
        db.putRaw(STATUS, statusRow(account, "ACTIVE", null));

        assertThat(adapter.open(account, material(raw()))).isInstanceOf(OpenResult.AccountDenied.class);
        assertThat(db.itemCount(IDENTITY)).isZero();
    }

    @Test
    void suspendedAccountDeniesOpenAtomically() {
        setUp();
        db.putRaw(STATUS, statusRow(account, "SUSPENDED", "GRANTED"));

        assertThat(adapter.open(account, material(raw()))).isInstanceOf(OpenResult.AccountDenied.class);
        assertThat(db.itemCount(IDENTITY)).isZero();
    }

    @Test
    void markerAfterFamilyCreationDeniesButLaterFamilyIsAllowed() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        clock.now = Instant.ofEpochSecond(T0 + 2);
        db.setAttribute(STATUS, Map.of("accountId", s(account.toString())), "revokedAfter", n(T0 + 1));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.AccountDenied.class);
        // 차단 뒤에 만든 family는 마커보다 새것이므로 허용된다(D6 마커 방식).
        assertThat(adapter.open(account, material(raw()))).isInstanceOf(OpenResult.Opened.class);
    }

    @Test
    void pendingRevokeMarkerDeniesWithEntitlementResultWithoutRevoke() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"), "createdAt", n(T0)));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.EntitlementDenied.class);
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
        assertThat(adapter.open(account, material(raw()))).isInstanceOf(OpenResult.EntitlementDenied.class);
    }

    @Test
    void resolvedRevokeMarkerDoesNotBlock() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"),
                "createdAt", n(T0), "resolvedAt", n(T0)));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Rotated.class);
    }

    // ---- 장애 주입 ----------------------------------------------------------------------

    @Test
    void sdkFailureBeforeCommitIsUnavailableWithoutRevokeOrPartialWrite() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String familyId = openFamily(r1);
        int rowsBefore = db.itemCount(IDENTITY);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT,
                InMemoryDynamoDb.sdkFailure("timeout"), null));

        assertThat(adapter.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Unavailable.class);
        assertThat(db.itemCount(IDENTITY)).isEqualTo(rowsBefore);
        assertThat(db.item(IDENTITY, rtKey(r1))).doesNotContainKey("consumedAt");
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
        // 장애 뒤 같은 토큰은 정상적으로 회전된다.
        assertThat(adapter.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Rotated.class);
    }

    @Test
    void lostResponseAfterCommitShowsUpAsReuseOnNextPresentation() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String familyId = openFamily(r1);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.COMMIT_THEN_THROW,
                InMemoryDynamoDb.sdkFailure("response lost"), null));

        assertThat(adapter.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Unavailable.class);
        // 커밋은 됐으므로 클라이언트가 옛 토큰을 다시 내면 재사용으로 드러나 family가 폐기된다.
        assertThat(adapter.rotate(material(r1), material(raw()))).isEqualTo(new RotationResult.Reused(familyId));
    }

    @Test
    void conflictRereadsThreeTimesThenUnavailableWithoutRevoke() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        for (int i = 0; i < 4; i++) {
            db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null, null));
        }
        int before = db.transactCalls();

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Unavailable.class);
        assertThat(db.transactCalls() - before).isEqualTo(4);
        assertThat(db.item(IDENTITY, rtKey(r1))).doesNotContainKey("consumedAt");
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
    }

    @Test
    void conflictThenConcurrentConsumeIsReuse() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null,
                () -> db.setAttribute(IDENTITY, rtKey(r1), "consumedAt", n(T0))));

        assertThat(adapter.rotate(material(r1), material(raw()))).isEqualTo(new RotationResult.Reused(familyId));
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).containsKey("revokedAt");
    }

    @Test
    void conflictThenRecoversOnRetry() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        openFamily(r1);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null, null));

        assertThat(adapter.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Rotated.class);
    }

    @Test
    void randomKeyCollisionIsUnavailableNotRevoke() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String familyId = openFamily(r1);
        db.putRaw(IDENTITY, Map.of("pk", s("RT#" + material(r2).tokenHash()), "sk", s("TOKEN")));

        assertThat(adapter.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Unavailable.class);
        assertThat(db.item(IDENTITY, rtKey(r1))).doesNotContainKey("consumedAt");
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
    }

    @Test
    void openCollisionIsUnavailable() {
        setUp();
        String r1 = raw();
        db.putRaw(IDENTITY, Map.of("pk", s("RT#" + material(r1).tokenHash()), "sk", s("TOKEN")));

        assertThat(adapter.open(account, material(r1))).isInstanceOf(OpenResult.Unavailable.class);
    }

    @Test
    void malformedCountersFailClosed() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        db.setAttribute(IDENTITY, rtKey(r1), "expiresAt", s("not-a-number"));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Unavailable.class);
    }

    @Test
    void revokeFamilyIsIdempotent() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        adapter.revokeFamily(account, familyId, "X");
        // 이미 폐기된 family를 다시 폐기해도 예외 없이 성공이다.
        adapter.revokeFamily(account, familyId, "X");
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).containsKey("revokedAt");
    }

    // ---- 감사 항목·TTL 여유 ---------------------------------------------------------------

    private List<Map<String, AttributeValue>> auditItems() {
        return db.items(IDENTITY).stream().filter(row -> row.get("sk").s().startsWith("AUDIT#")).toList();
    }

    @Test
    void reuseWritesExactlyOneAuditItemWithoutTokenMaterial() {
        setUp();
        String r1 = raw();
        String r2 = raw();
        String r3 = raw();
        String familyId = openFamily(r1);
        adapter.rotate(material(r1), material(r2));

        assertThat(adapter.rotate(material(r1), material(r3))).isEqualTo(new RotationResult.Reused(familyId));

        List<Map<String, AttributeValue>> audits = auditItems();
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0).get("action").s()).isEqualTo("REUSE");
        assertThat(audits.get(0).get("familyId").s()).isEqualTo(familyId);
        assertThat(audits.get(0).get("pk").s()).isEqualTo("ACCT#" + account);
        // 감사 항목에도 토큰이나 해시 원문이 없다.
        assertThat(db.allStringValues()).doesNotContain(r1, r2, r3, material(r1).tokenHash());
    }

    @Test
    void concurrentLoserIsAuditedAsConcurrentLoser() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null,
                () -> db.setAttribute(IDENTITY, rtKey(r1), "consumedAt", n(T0))));

        assertThat(adapter.rotate(material(r1), material(raw()))).isEqualTo(new RotationResult.Reused(familyId));
        assertThat(auditItems()).hasSize(1);
        assertThat(auditItems().get(0).get("action").s()).isEqualTo("CONCURRENT_LOSER");
    }

    @Test
    void failedRevokeWritesNoAuditAndReturnsUnavailable() {
        setUp();
        String r1 = raw();
        String familyId = openFamily(r1);
        db.setAttribute(IDENTITY, rtKey(r1), "consumedAt", n(T0));
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT,
                InMemoryDynamoDb.sdkFailure("timeout"), null));

        assertThat(adapter.rotate(material(r1), material(raw()))).isInstanceOf(RotationResult.Unavailable.class);
        assertThat(auditItems()).isEmpty();
        assertThat(db.item(IDENTITY, familyKey(account, familyId))).doesNotContainKey("revokedAt");
    }

    @Test
    void consumedRetentionExtendsRowTtlBeyondAbsoluteExpiry() {
        setUp();
        DynamoRefreshTokenAdapter retained = new DynamoRefreshTokenAdapter(
                db, IDENTITY, STATUS, clock, 0, Duration.ofDays(7));
        String r1 = raw();
        String r2 = raw();
        assertThat(retained.open(account, material(r1))).isInstanceOf(OpenResult.Opened.class);
        assertThat(retained.rotate(material(r1), material(r2))).isInstanceOf(RotationResult.Rotated.class);

        long absolute = T0 + RefreshTokenLifetime.ABSOLUTE.getSeconds();
        assertThat(Long.parseLong(db.item(IDENTITY, rtKey(r2)).get("ttl").n()))
                .isEqualTo(absolute + Duration.ofDays(7).getSeconds());
    }

    @Test
    void defaultRetentionKeepsTtlAtAbsoluteExpiry() {
        setUp();
        String r1 = raw();
        openFamily(r1);
        assertThat(Long.parseLong(db.item(IDENTITY, rtKey(r1)).get("ttl").n()))
                .isEqualTo(T0 + RefreshTokenLifetime.ABSOLUTE.getSeconds());
    }

    @Test
    void negativeConsumedRetentionIsRejected() {
        setUp();
        assertThatThrownBy(() -> new DynamoRefreshTokenAdapter(
                db, IDENTITY, STATUS, clock, 0, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 경쟁 -------------------------------------------------------------------------

    @Test
    void twentyConcurrentRotationsOfSameTokenYieldAtMostOneSuccess() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            for (int iteration = 0; iteration < 50; iteration++) {
                setUp();
                String r1 = raw();
                String familyId = openFamily(r1);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Attempt>> futures = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    String next = raw();
                    futures.add(pool.submit(callable(start, r1, next)));
                }
                start.countDown();

                List<Attempt> attempts = new ArrayList<>();
                for (Future<Attempt> f : futures) {
                    attempts.add(f.get());
                }
                long rotated = attempts.stream().filter(a -> a.result instanceof RotationResult.Rotated).count();
                assertThat(rotated).as("iteration %d", iteration).isLessThanOrEqualTo(1);
                assertThat(rotated).as("iteration %d", iteration).isEqualTo(1);
                assertThat(db.item(IDENTITY, familyKey(account, familyId))).containsKey("revokedAt");

                Attempt winner = attempts.stream().filter(a -> a.result instanceof RotationResult.Rotated)
                        .findFirst().orElseThrow();
                assertThat(adapter.rotate(material(winner.next), material(raw())))
                        .as("winner token after reuse revoke").isNotInstanceOf(RotationResult.Rotated.class);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void blockRacingWithOpenAndRotateNeverCommitsAfterBlock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            for (int iteration = 0; iteration < 50; iteration++) {
                setUp();
                clock.now = Instant.ofEpochSecond(T0);
                String seed = raw();
                openFamily(seed);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        return adapter.open(account, material(raw()));
                    }));
                    futures.add(pool.submit(() -> {
                        start.await();
                        return adapter.rotate(material(seed), material(raw()));
                    }));
                }
                Future<Long> block = pool.submit(() -> {
                    start.await();
                    // 차단 마커는 현재 시각(T0)으로 쓴다. family 생성 시각 T0과 같으므로 엄격 부등호가 거부한다.
                    return db.setAttribute(STATUS, Map.of("accountId", s(account.toString())),
                            "revokedAfter", n(T0));
                });
                start.countDown();
                long blockSeq = block.get();
                for (Future<?> f : futures) {
                    f.get();
                }
                // 차단 커밋 뒤에 생긴 토큰 행이 없어야 한다.
                for (Map<String, AttributeValue> row : db.items(IDENTITY)) {
                    if (row.get("pk").s().startsWith("RT#")) {
                        long seq = db.committedSequence(IDENTITY, Map.of("pk", row.get("pk"), "sk", row.get("sk")));
                        assertThat(seq).as("iteration %d", iteration).isLessThan(blockSeq);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<Attempt> callable(CountDownLatch start, String presented, String next) {
        return () -> {
            start.await();
            return new Attempt(next, adapter.rotate(material(presented), material(next)));
        };
    }

    private record Attempt(String next, RotationResult result) {
    }

    /** 시간을 테스트가 직접 움직인다. TTL과 무관하게 판정 시각을 준다. */
    static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
