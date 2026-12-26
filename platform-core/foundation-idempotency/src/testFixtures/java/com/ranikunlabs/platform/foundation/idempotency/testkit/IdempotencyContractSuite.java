package com.ranikunlabs.platform.foundation.idempotency.testkit;

import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome.Created;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome.KeyReused;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyOutcome.Replayed;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyRecord;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyScope;
import com.ranikunlabs.platform.foundation.idempotency.IdempotencyStore;
import com.ranikunlabs.platform.foundation.idempotency.IdempotentWriteRejectedException;
import com.ranikunlabs.platform.foundation.idempotency.RequestFingerprint;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 멱등 생성 저장소 계약 시험(TCK). 모든 구현은 이 클래스를 상속하고 {@link #newSubject}만 구현해 같은 시험을 통과해야 한다.
 *
 * <p>단언은 저장소 중립 결과({@link IdempotencyOutcome}), 저장소 중립 예외({@link IdempotentWriteRejectedException},
 * {@link IllegalArgumentException})만 쓴다. Spring·JPA·AWS 예외 타입은 여기서 단언하지 않는다.
 * 각 테스트는 새 Subject를 받으므로 테스트끼리 상태를 공유하지 않는다.
 */
public abstract class IdempotencyContractSuite {

    /** 구현 한 벌과 시험용 보조 조작(업무 리소스 직접 시드·조회). */
    public interface Subject {
        IdempotencyStore store();

        /** 멱등 기록 없이 업무 리소스를 미리 넣는다(업무 쓰기 거절을 만들기 위한 시드). */
        void seedResource(String resourceId);

        boolean resourceExists(String resourceId);

        long resourceCount();
    }

    protected abstract Subject newSubject();

    protected static final String FP_A = RequestFingerprint.of("{\"amount\":100,\"currency\":\"KRW\"}");
    protected static final String FP_B = RequestFingerprint.of("{\"amount\":200,\"currency\":\"KRW\"}");

    protected static IdempotencyScope scope(String key) {
        return new IdempotencyScope("owner-1", "resource.create.v1", key);
    }

    protected static String freshId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "");
    }

    // ---- (1) 계약 형식 ----------------------------------------------------------------------

    @Test
    public void fingerprintHasVersionedSha256FormatAndIsStable() {
        assertThat(FP_A).startsWith("v1:sha256:").hasSize("v1:sha256:".length() + 64);
        assertThat(RequestFingerprint.of("{\"amount\":100,\"currency\":\"KRW\"}")).isEqualTo(FP_A);
        assertThat(FP_A).isNotEqualTo(FP_B);
        assertThat(RequestFingerprint.isWellFormed(FP_A)).isTrue();
    }

    @Test
    public void malformedFingerprintIsRejectedBeforeAnyWrite() {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("BAD"));

        assertThatThrownBy(() -> s.store().createOnce(sc, "sha256:abc", freshId("R")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(s.store().find(sc)).isEmpty();
        assertThat(s.resourceCount()).isZero();
    }

    // ---- (2) 첫 요청·재생·충돌 -------------------------------------------------------------

    @Test
    public void firstRequestCreatesResourceAndRecord() {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("K1"));
        String rid = freshId("R");

        assertThat(s.store().createOnce(sc, FP_A, rid)).isEqualTo(new Created(rid));
        assertThat(s.resourceExists(rid)).isTrue();
        assertThat(s.store().find(sc)).hasValue(new IdempotencyRecord(sc, FP_A, rid));
    }

    @Test
    public void sameKeySameFingerprintReplaysTheFirstResourceAndCreatesNothing() {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("K2"));
        String first = freshId("R");
        String candidate = freshId("R");
        s.store().createOnce(sc, FP_A, first);

        assertThat(s.store().createOnce(sc, FP_A, candidate)).isEqualTo(new Replayed(first));
        assertThat(s.resourceCount()).isEqualTo(1);
        assertThat(s.resourceExists(candidate)).as("replay must not create the candidate").isFalse();
    }

    @Test
    public void sameKeyDifferentFingerprintIsKeyReusedAndLeavesRecordAlone() {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("K3"));
        String first = freshId("R");
        s.store().createOnce(sc, FP_A, first);

        String candidate = freshId("R");
        assertThat(s.store().createOnce(sc, FP_B, candidate)).isEqualTo(new KeyReused());
        assertThat(s.resourceExists(candidate)).isFalse();
        assertThat(s.resourceCount()).isEqualTo(1);
        assertThat(s.store().find(sc)).hasValue(new IdempotencyRecord(sc, FP_A, first));
    }

    @Test
    public void scopeIsSeparatedByOwnerOperationAndKey() {
        Subject s = newSubject();
        String key = freshId("SHARED");
        IdempotencyScope base = new IdempotencyScope("owner-a", "resource.create.v1", key);

        assertThat(s.store().createOnce(base, FP_A, freshId("R"))).isInstanceOf(Created.class);
        assertThat(s.store().createOnce(new IdempotencyScope("owner-b", "resource.create.v1", key), FP_A,
                freshId("R"))).isInstanceOf(Created.class);
        assertThat(s.store().createOnce(new IdempotencyScope("owner-a", "resource.other.v1", key), FP_A,
                freshId("R"))).isInstanceOf(Created.class);
        assertThat(s.resourceCount()).isEqualTo(3);
    }

    // ---- (3) 원자성 -------------------------------------------------------------------------

    @Test
    public void rejectedBusinessWriteLeavesNoRecordAndDoesNotBurnTheKey() {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("K4"));
        String taken = freshId("TAKEN");
        s.seedResource(taken);

        assertThatThrownBy(() -> s.store().createOnce(sc, FP_A, taken))
                .isInstanceOf(IdempotentWriteRejectedException.class);
        assertThat(s.store().find(sc)).as("no idempotency record may remain after a rejected write").isEmpty();

        String retry = freshId("R");
        assertThat(s.store().createOnce(sc, FP_A, retry)).as("the key is still usable after rollback")
                .isEqualTo(new Created(retry));
        assertThat(s.resourceCount()).isEqualTo(2);
    }

    // ---- (4) 동시성 -------------------------------------------------------------------------

    @Test
    public void concurrentSameKeySameFingerprintCreatesExactlyOneResource() throws Exception {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("RACE"));
        List<IdempotencyOutcome> outcomes = runConcurrently(s.store(), sc, 16, i -> FP_A);

        List<IdempotencyOutcome.Created> created = outcomes.stream()
                .filter(o -> o instanceof Created).map(o -> (Created) o).toList();
        assertThat(created).as("exactly one creator").hasSize(1);
        String winner = created.get(0).resourceId();
        assertThat(outcomes).allSatisfy(o -> {
            if (o instanceof Replayed r) {
                assertThat(r.resourceId()).isEqualTo(winner);
            } else {
                assertThat(o).isInstanceOf(Created.class);
            }
        });
        assertThat(s.resourceCount()).isEqualTo(1);
        assertThat(s.resourceExists(winner)).isTrue();
    }

    @Test
    public void concurrentSameKeyMixedFingerprintsCreatesOneAndRejectsTheRest() throws Exception {
        Subject s = newSubject();
        IdempotencyScope sc = scope(freshId("RACE-MIX"));
        List<IdempotencyOutcome> outcomes = runConcurrently(s.store(), sc, 16, i -> i % 2 == 0 ? FP_A : FP_B);

        long created = outcomes.stream().filter(o -> o instanceof Created).count();
        assertThat(created).as("exactly one creator").isEqualTo(1);
        assertThat(outcomes.stream().filter(o -> o instanceof KeyReused || o instanceof Replayed).count())
                .isEqualTo(15);
        assertThat(s.resourceCount()).isEqualTo(1);
        assertThat(s.store().find(sc)).isPresent();
    }

    private static List<IdempotencyOutcome> runConcurrently(
            IdempotencyStore store, IdempotencyScope sc, int threads, java.util.function.IntFunction<String> fingerprint)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier start = new CyclicBarrier(threads);
            List<Future<IdempotencyOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String candidate = freshId("RC");
                String fp = fingerprint.apply(i);
                futures.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return store.createOnce(sc, fp, candidate);
                }));
            }
            List<IdempotencyOutcome> outcomes = new ArrayList<>();
            for (Future<IdempotencyOutcome> future : futures) {
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }
}
