package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import com.ranikunlabs.platform.identity.contract.IdentityPortContractTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract of {@link TokenSessionPort} on the DynamoDB adapter (RPL-563, T-03·T-06). Each case states the judgment of
 * the JPA adapter ({@code TokenSessionJpaAdapter}): one session per account, a rotated token stops resolving, a lost
 * rotation race is an {@link IllegalStateException}, a blocked or missing account gets the same refusals at login,
 * delete is idempotent. The DynamoDB side runs against the in-memory DynamoDB double, not DynamoDB Local.
 */
class DynamoTokenSessionAdapterTest extends IdentityPortContractTest<TokenSessionPort> {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "acct-status";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
    private static final OffsetDateTime EXP = OffsetDateTime.parse("2030-01-01T00:00:00Z");
    private static final OffsetDateTime EXP2 = OffsetDateTime.parse("2030-02-01T00:00:00Z");

    private InMemoryDynamoDb db;
    private final UUID account = UUID.randomUUID();

    @Override
    protected TokenSessionPort createPort() {
        db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
        seedStatus(account, "ACTIVE");
        // Identity 역할에 있는 동작만 통과시킨다(계약 §17.3).
        return new DynamoTokenSessionAdapter(new IamBoundedDynamoDb(db).client(), IDENTITY, STATUS, CLOCK, 0);
    }

    private void seedStatus(UUID id, String status) {
        db.putRaw(STATUS, Map.of(
                "accountId", AttributeValue.builder().s(id.toString()).build(),
                "accountStatus", AttributeValue.builder().s(status).build(),
                "version", AttributeValue.builder().n("1").build()));
    }

    @Test
    void storedSessionResolvesByTokenWithAccountAndExpiry() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);

        Optional<RefreshSession> found = port.findByToken("token-1");
        assertThat(found).isPresent();
        assertThat(found.get().accountId()).isEqualTo(account);
        assertThat(found.get().tokenValue()).isEqualTo("token-1");
        assertThat(found.get().expiresAt().toInstant()).isEqualTo(EXP.toInstant());
        assertThat(port.findByToken("unknown")).isEmpty();
    }

    @Test
    void secondLoginReplacesTheSingleSession() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        port.replaceForAccount(account, "token-2", EXP2);

        assertThat(port.findByToken("token-1")).isEmpty();
        assertThat(port.findByToken("token-2")).isPresent();
        assertThat(db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("GSESS#")).count()).isEqualTo(1);
    }

    @Test
    void rotationInvalidatesTheOldTokenAndKeepsTheAccount() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();

        port.rotate(session, "token-2", EXP2);

        assertThat(port.findByToken("token-1")).isEmpty();
        RefreshSession rotated = port.findByToken("token-2").orElseThrow();
        assertThat(rotated.accountId()).isEqualTo(account);
        assertThat(rotated.expiresAt().toInstant()).isEqualTo(EXP2.toInstant());
    }

    @Test
    void rotatingAnAlreadyRotatedSessionFailsLikeTheJpaAdapter() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();
        port.rotate(session, "token-2", EXP2);

        assertThatThrownBy(() -> port.rotate(session, "token-3", EXP2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Refresh session rotation target is no longer available");
        assertThat(port.findByToken("token-2")).isPresent();
        assertThat(port.findByToken("token-3")).isEmpty();
    }

    @Test
    void rotatingARevokedSessionFails() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();
        port.deleteForAccount(account);

        assertThatThrownBy(() -> port.rotate(session, "token-2", EXP2)).isInstanceOf(IllegalStateException.class);
        assertThat(port.findByToken("token-2")).isEmpty();
    }

    @Test
    void concurrentRotationOfOneTokenHasExactlyOneWinner() throws Exception {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();
        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger();
        AtomicInteger lost = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            String next = "next-" + i;
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    port.rotate(session, next, EXP2);
                    won.incrementAndGet();
                } catch (IllegalStateException loser) {
                    lost.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(won.get()).isEqualTo(1);
        assertThat(lost.get()).isEqualTo(callers - 1);
        long live = java.util.stream.IntStream.range(0, callers).filter(i -> port.findByToken("next-" + i).isPresent()).count();
        assertThat(live).isEqualTo(1);
    }

    @Test
    void logoutRevokeDeletesTheSessionAndIsIdempotent() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);

        port.deleteForAccount(account);
        port.deleteForAccount(account);
        port.deleteForAccount(UUID.randomUUID());

        assertThat(port.findByToken("token-1")).isEmpty();
    }

    @Test
    void aRevokedSessionStaysRevokedUntilTheNextLogin() {
        TokenSessionPort port = createPort();
        for (int round = 0; round < 2; round++) {
            port.replaceForAccount(account, "token-" + round, EXP);
            RefreshSession session = port.findByToken("token-" + round).orElseThrow();
            port.deleteForAccount(account);

            assertThat(port.findByToken("token-" + round)).isEmpty();
            assertThatThrownBy(() -> port.rotate(session, "stolen", EXP2)).isInstanceOf(IllegalStateException.class);
            port.delete(session);
        }
        assertThat(db.items(IDENTITY)).filteredOn(i -> i.get("pk").s().startsWith("GSESS#")).singleElement().satisfies(row ->
                assertThat(row).containsKeys("revokedAt", "ttl").doesNotContainKey("tokenHash"));

        port.replaceForAccount(account, "token-new", EXP);
        assertThat(port.findByToken("token-new")).isPresent();
        assertThat(port.findByToken("token-0")).isEmpty();
        assertThat(port.findByToken("token-1")).isEmpty();
    }

    @Test
    void revokingAnAccountWithoutASessionWritesNothing() {
        TokenSessionPort port = createPort();

        port.deleteForAccount(account);

        assertThat(db.items(IDENTITY)).isEmpty();
    }

    @Test
    void deleteBySessionRemovesOnlyThatTokenAndIgnoresAStaleOne() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession old = port.findByToken("token-1").orElseThrow();
        port.rotate(old, "token-2", EXP2);

        port.delete(old); // stale: the session already moved to token-2
        assertThat(port.findByToken("token-2")).isPresent();

        port.delete(port.findByToken("token-2").orElseThrow());
        assertThat(port.findByToken("token-2")).isEmpty();
        port.delete(old); // already gone: no error
    }

    @Test
    void blockedAccountGetsNoSessionAndTheLoginRefusal() {
        TokenSessionPort port = createPort();
        seedStatus(account, "SUSPENDED");

        assertThatThrownBy(() -> port.replaceForAccount(account, "token-1", EXP))
                .isInstanceOf(InvalidCredentialsException.class);
        assertThat(port.findByToken("token-1")).isEmpty();
        assertThat(db.items(IDENTITY)).isEmpty();
    }

    @Test
    void missingAccountIsReportedAsNotFound() {
        TokenSessionPort port = createPort();

        assertThatThrownBy(() -> port.replaceForAccount(UUID.randomUUID(), "token-1", EXP))
                .isInstanceOf(IdentityAccountNotFoundException.class);
    }

    @Test
    void blockAfterLoginThenRevokeLeavesNoUsableSession() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        seedStatus(account, "SUSPENDED");
        port.deleteForAccount(account);

        assertThat(port.findByToken("token-1")).isEmpty();
        assertThatThrownBy(() -> port.replaceForAccount(account, "token-2", EXP))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void rawTokenIsNeverStored() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "secret-refresh-token", EXP);
        port.rotate(port.findByToken("secret-refresh-token").orElseThrow(), "secret-refresh-token-2", EXP2);

        assertThat(db.allStringValues()).noneMatch(v -> v.contains("secret-refresh-token"));
    }

    @Test
    void aTransactionConflictIsRetriedWithTheSameRequest() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null, null));

        port.rotate(session, "token-2", EXP2);

        assertThat(port.findByToken("token-2")).isPresent();
    }

    @Test
    void persistentConflictFailsClosedAndLeavesTheOldTokenValid() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        RefreshSession session = port.findByToken("token-1").orElseThrow();
        for (int i = 0; i < 3; i++) {
            db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.CONFLICT, null, null));
        }

        assertThatThrownBy(() -> port.rotate(session, "token-2", EXP2)).isInstanceOf(TokenSessionStoreException.class);
        assertThat(port.findByToken("token-1")).isPresent();
    }

    @Test
    void storageFailureOnReadFailsClosed() {
        TokenSessionPort port = createPort();
        port.replaceForAccount(account, "token-1", EXP);
        db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT,
                InMemoryDynamoDb.sdkFailure("down"), null));

        assertThatThrownBy(() -> port.rotate(port.findByToken("token-1").orElseThrow(), "token-2", EXP2))
                .isInstanceOf(TokenSessionStoreException.class);
        assertThat(port.findByToken("token-1")).isPresent();
    }
}
