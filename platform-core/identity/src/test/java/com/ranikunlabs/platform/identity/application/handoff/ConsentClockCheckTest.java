package com.ranikunlabs.platform.identity.application.handoff;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.IdentityAccountStatusProperties;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 동의 확정의 시계 검사(계약 G2 (2-a)·(3-a), DEC-150). 벽시계와 monotonic을 따로 움직여 확인한다. */
class ConsentClockCheckTest {

    private static final long NOW = 1_800_000_000L;
    private static final String INTERACTION = "interaction-uid-0001";

    private final UUID account = UUID.randomUUID();
    private final List<HandoffRecord> written = new ArrayList<>();
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ConsentClock.class);

    private long wallMillis = NOW * 1000;
    private long nanos = 5_000_000_000L;
    private boolean wallBroken;
    private boolean monotonicBroken;
    private int consumed;
    private Runnable beforeConsume = () -> { };
    private Runnable duringConsume = () -> { };

    private final Clock wall = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis()); }
        @Override public long millis() {
            if (wallBroken) {
                throw new IllegalStateException("wall clock");
            }
            return wallMillis;
        }
    };

    private final AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);

    private final ConsentConfirmTokenPort tokens = claim -> {
        consumed++;
        duringConsume.run();
        return ConsentConfirmTokenPort.Outcome.CONSUMED;
    };

    private final IdentityHandoffStorePort store = record -> written.add(record);

    private final IdentityBridgeHandoffService service = new IdentityBridgeHandoffService(mirror, store, tokens,
            ConsentConfirmTokenIssuePort.DENY_ALL, wall, this::monotonic, 45L, new SecureRandom(), false);

    private long monotonic() {
        if (monotonicBroken) {
            throw new IllegalStateException("monotonic clock");
        }
        return nanos;
    }

    @BeforeEach
    void capture() {
        when(mirror.read(account)).thenAnswer(read -> {
            beforeConsume.run();
            return Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED"));
        });
        events.start();
        logger.addAppender(events);
    }

    @AfterEach
    void release() {
        logger.detachAppender(events);
    }

    private void elapse(Duration both) {
        wallMillis += both.toMillis();
        nanos += both.toNanos();
    }

    private void confirm() {
        service.createHandoff(account, "client-42", INTERACTION, "a".repeat(64), "t".repeat(43), "1".repeat(64),
                "read write", LoginEvidence.password(Math.floorDiv(wallMillis, 1000L), INTERACTION, "login-ref"),
                Math.floorDiv(wallMillis, 1000L));
    }

    private void refusedForClock(String event) {
        assertThatThrownBy(this::confirm).isInstanceOfSatisfying(HandoffFailureException.class,
                refused -> assertThat(refused.reason()).isEqualTo(Reason.CLOCK_UNRELIABLE));
        assertThat(written).isEmpty();
        assertThat(events.list).singleElement().satisfies(logged -> {
            assertThat(logged.getFormattedMessage()).isEqualTo("dev ai request refused: reason=" + event);
            assertThat(logged.getThrowableProxy()).isNull();
        });
    }

    @Test
    void 두_시계가_함께_흐르면_두번째_검사를_통과한_시각으로_기록한다() {
        beforeConsume = () -> elapse(Duration.ofSeconds(1));
        duringConsume = () -> elapse(Duration.ofSeconds(4));

        confirm();

        assertThat(written).singleElement().satisfies(record -> {
            assertThat(record.consentedAt()).isEqualTo(NOW + 5);
            assertThat(record.createdAt()).isEqualTo(NOW + 5);
            assertThat(record.expiresAt()).isEqualTo(NOW + 65);
        });
        assertThat(events.list).isEmpty();
    }

    /** 계약 §5.5: 상태를 읽기 시작한 때부터 시각을 기록할 때까지 5초 이하다. */
    @Test
    void 상태를_읽기_시작한_뒤_5초까지_통과하고_넘으면_기록하지_않는다() {
        duringConsume = () -> elapse(Duration.ofSeconds(5));
        confirm();
        assertThat(written).singleElement().satisfies(record -> assertThat(record.consentedAt()).isEqualTo(NOW + 5));

        for (Duration late : List.of(Duration.ofMillis(5_001), Duration.ofSeconds(20))) {
            written.clear();
            events.list.clear();
            duringConsume = () -> elapse(late);
            refusedForClock("status_read_too_old");
        }

        duringConsume = () -> { };
        confirm();
        assertThat(written).as("다시 시도하면 새 기준점으로 통과한다").hasSize(1);
    }

    @Test
    void 소비_전에_5초를_넘으면_토큰을_소비하지_않는다() {
        beforeConsume = () -> elapse(Duration.ofMillis(5_001));
        refusedForClock("status_read_too_old");
        assertThat(consumed).isZero();
    }

    @Test
    void 기록한_동의_시각은_회수_시각을_넘지_않는다() {
        for (int seconds = 0; seconds <= 30; seconds++) {
            written.clear();
            events.list.clear();
            Duration processing = Duration.ofSeconds(seconds);
            long[] revokedAfter = new long[1];
            duringConsume = () -> {
                revokedAfter[0] = Math.floorDiv(wallMillis, 1000L) + IdentityAccountStatusProperties.MIN_CLOCK_SKEW_SECONDS;
                elapse(processing);
            };
            if (seconds > 5) {
                refusedForClock("status_read_too_old");
            } else {
                confirm();
                assertThat(written).singleElement()
                        .satisfies(record -> assertThat(record.consentedAt()).isLessThanOrEqualTo(revokedAfter[0]));
            }
        }
    }

    @Test
    void 차이가_한계값과_같으면_통과하고_넘으면_거부한다() {
        duringConsume = () -> wallMillis += ConsentClock.SKEW_LIMIT_MILLIS;
        confirm();
        assertThat(written).hasSize(1);

        written.clear();
        duringConsume = () -> wallMillis += ConsentClock.SKEW_LIMIT_MILLIS + 1;
        refusedForClock("clock_discontinuous");
    }

    @Test
    void 소비_전에_뒤로_가면_토큰을_소비하지_않는다() {
        beforeConsume = () -> wallMillis -= 1;
        refusedForClock("clock_regressed");
        assertThat(consumed).isZero();
    }

    @Test
    void 소비_뒤에_뒤로_가면_기록하지_않는다() {
        duringConsume = () -> wallMillis -= 1;
        refusedForClock("clock_regressed");
        assertThat(consumed).isEqualTo(1);
    }

    @Test
    void 소비_전에_앞으로_튀면_토큰을_소비하지_않는다() {
        beforeConsume = () -> wallMillis += 11_000;
        refusedForClock("clock_discontinuous");
        assertThat(consumed).isZero();
    }

    @Test
    void 소비_뒤에_앞으로_튀면_기록하지_않는다() {
        duringConsume = () -> wallMillis += 11_000;
        refusedForClock("clock_discontinuous");
        assertThat(consumed).isEqualTo(1);
    }

    @Test
    void 요청_안에서_벽시계만_멈춰도_거부한다() {
        duringConsume = () -> nanos += Duration.ofSeconds(11).toNanos();
        refusedForClock("clock_discontinuous");
        assertThat(consumed).isEqualTo(1);
    }

    @Test
    void 벽시계를_읽지_못하면_소비_전과_후_모두_거부한다() {
        wallBroken = true;
        assertThatThrownBy(() -> service.createHandoff(account, "client-42", INTERACTION, "a".repeat(64), "t".repeat(43),
                "1".repeat(64), "read write", LoginEvidence.password(NOW, INTERACTION, "login-ref"), NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        refused -> assertThat(refused.reason()).isEqualTo(Reason.CLOCK_UNRELIABLE));
        assertThat(consumed).isZero();

        wallBroken = false;
        events.list.clear();
        duringConsume = () -> wallBroken = true;
        refusedForClock("clock_unreadable");
        assertThat(consumed).isEqualTo(1);
    }

    @Test
    void monotonic을_읽지_못하면_소비_전과_후_모두_거부한다() {
        monotonicBroken = true;
        refusedForClock("clock_unreadable");
        assertThat(consumed).isZero();

        monotonicBroken = false;
        events.list.clear();
        duringConsume = () -> monotonicBroken = true;
        refusedForClock("clock_unreadable");
        assertThat(consumed).isEqualTo(1);
    }

    @Test
    void 이전_요청이_본_시각보다_이르면_거부하고_따라잡으면_다시_통과한다() {
        confirm();
        written.clear();

        wallMillis -= 2_000;
        refusedForClock("clock_regressed");
        assertThat(consumed).isEqualTo(1);

        elapse(Duration.ofSeconds(2));
        confirm();
        assertThat(written).hasSize(1);
    }

    @Test
    void 몇_시간_쉰_뒤_첫_요청은_monotonic이_멈춰_있었어도_통과한다() {
        confirm();
        wallMillis += Duration.ofHours(6).toMillis();
        confirm();
        assertThat(written).hasSize(2);
        assertThat(written.get(1).consentedAt()).isEqualTo(NOW + Duration.ofHours(6).toSeconds());
        assertThat(events.list).isEmpty();
    }

    @Test
    void 스냅샷_복원_뒤_첫_요청은_monotonic이_작아지거나_커져도_통과한다() {
        // 서비스는 스냅샷 전에 만들어졌고, 복원된 실행 환경의 monotonic 값은 이전 값과 이어지지 않는다.
        for (long restored : new long[] {-9_000_000_000_000L, 1L, 9_000_000_000_000_000L}) {
            wallMillis += Duration.ofDays(3).toMillis();
            nanos = restored;
            duringConsume = () -> elapse(Duration.ofMillis(200));
            confirm();
        }
        assertThat(written).hasSize(3);
        assertThat(events.list).isEmpty();
    }

    /** 먼저 읽은 요청이 비교하기 전에 다른 요청이 더 늦은 시각을 읽는 순서를 강제로 만든다. */
    @Test
    void 동시에_온_요청은_읽는_순서_때문에_거부되지_않는다() throws Exception {
        AtomicReference<ConsentClock> shared = new AtomicReference<>();
        FutureTask<Long> later = new FutureTask<>(() -> shared.get().begin().startSeconds());
        Thread other = new Thread(later);
        Clock interleaved = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(millis()); }
            @Override public long millis() {
                if (Thread.currentThread() == other) {
                    return NOW * 1000 + 1_000;
                }
                other.start();
                // 다른 요청이 끝까지 읽었거나, 이 요청이 비교를 마치기를 기다리며 막힐 때까지 기다린다.
                while (other.getState() != Thread.State.BLOCKED && other.getState() != Thread.State.TERMINATED) {
                    Thread.onSpinWait();
                }
                return NOW * 1000;
            }
        };
        shared.set(new ConsentClock(interleaved, () -> 0L));

        assertThat(shared.get().begin().startSeconds()).isEqualTo(NOW);
        assertThat(later.get(10, TimeUnit.SECONDS)).isEqualTo(NOW + 1);
    }
}
