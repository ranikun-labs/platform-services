package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits.Period;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ranikunlabs.platform.documenthub.domain.RequestKind.AI_CREATE;
import static com.ranikunlabs.platform.documenthub.domain.RequestKind.READ;
import static com.ranikunlabs.platform.documenthub.domain.RequestKind.WEB_WRITE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("real-engine")
class DynamoRequestLimiterIntegrationTest {

    private static final RequestLimits LIMITS = new RequestLimits(3, 2, 5, 1, 2, 1, 2, 1, 2);
    private static final Instant START = Instant.parse("2026-01-02T03:04:00Z");
    private static final long MINUTE = START.getEpochSecond();
    private static final long DAY = Instant.parse("2026-01-02T00:00:00Z").getEpochSecond();

    private final AccountId account = new AccountId(UUID.randomUUID());
    private final SettableClock clock = new SettableClock();
    private final AtomicInteger calls = new AtomicInteger();
    private final RequestLimiter limiter = server();

    @Test
    void storedCountHasTheAgreedForm() {
        limiter.acquire(account, WEB_WRITE);
        limiter.acquire(account, WEB_WRITE);

        String pk = "RL#" + account.value() + "#WEB_WRITE";
        assertThat(stored(WEB_WRITE, Period.MINUTE, MINUTE)).isEqualTo(Map.of("pk", s(pk),
                "sk", s("MINUTE#" + MINUTE), "type", s("RL"), "schemaVersion", n(1), "count", n(2),
                "ttl", n(MINUTE + 120)));
        assertThat(stored(WEB_WRITE, Period.DAY, DAY)).isEqualTo(Map.of("pk", s(pk),
                "sk", s("DAY#" + DAY), "type", s("RL"), "schemaVersion", n(1), "count", n(2),
                "ttl", n(DAY + 86_460)));
        assertThat(LocalDocumentHubTable.items(account)).as("문서 파티션에는 쓰지 않는다").isEmpty();
    }

    @Test
    void countStartsAgainExactlyAtTheNextPeriod() {
        allow(READ, 3);
        assertLimited(READ, 60);
        clock.now = START.plusMillis(59_001);
        assertLimited(READ, 1);
        clock.now = START.plusMillis(59_999);
        assertLimited(READ, 1);
        clock.now = START.plusSeconds(60);
        allow(READ, 3);
        assertLimited(READ, 60);
    }

    @Test
    void dailyLimitHoldsAcrossMinutesAndEndsWithTheDay() {
        for (int minute = 0; minute < 2; minute++) {
            clock.now = START.plusSeconds(60 * minute);
            allow(WEB_WRITE, 2);
            // 분당 한도에서 거절된 요청은 하루 횟수를 쓰지 않는다.
            assertLimited(WEB_WRITE, 60);
            assertLimited(server(), WEB_WRITE, 60);
        }
        assertThat(stored(WEB_WRITE, Period.DAY, DAY).get("count")).isEqualTo(n(4));
        clock.now = START.plusSeconds(120);
        allow(WEB_WRITE, 1);
        long untilTomorrow = DAY + 86_400 - clock.now.getEpochSecond();
        assertLimited(WEB_WRITE, untilTomorrow);
        clock.now = clock.now.plusSeconds(60);
        assertLimited(WEB_WRITE, untilTomorrow - 60);
        clock.now = Instant.ofEpochSecond(DAY + 86_400);
        allow(WEB_WRITE, 2);
    }

    @Test
    void accountsAndKindsAreCountedApart() {
        allow(READ, 3);
        assertLimited(READ, 60);
        assertThatCode(() -> limiter.acquire(new AccountId(UUID.randomUUID()), READ)).doesNotThrowAnyException();
        allow(WEB_WRITE, 2);
        allow(AI_CREATE, 1);
        assertLimited(AI_CREATE, 60);
    }

    /** 서버가 여러 대여도 표 하나에서 센다. */
    @Test
    void concurrentRequestsNeverExceedTheLimit() throws Exception {
        for (int round = 0; round < 10; round++) {
            AccountId busy = new AccountId(UUID.randomUUID());
            List<RequestLimiter> servers = List.of(server(), server(), server());
            CyclicBarrier start = new CyclicBarrier(24);
            int allowed = 0;
            try (var executor = Executors.newFixedThreadPool(24)) {
                List<Future<Boolean>> results = new ArrayList<>();
                for (int index = 0; index < 24; index++) {
                    RequestLimiter server = servers.get(index % 3);
                    results.add(executor.submit(() -> {
                        start.await();
                        try {
                            server.acquire(busy, READ);
                            return true;
                        } catch (RequestLimitExceededException limited) {
                            return false;
                        }
                    }));
                }
                for (Future<Boolean> result : results) {
                    allowed += result.get() ? 1 : 0;
                }
            }
            assertThat(allowed).isEqualTo(3);
            assertThat(LocalDocumentHubTable.get(DocumentHubItems.requestCountKey(busy, READ, Period.MINUTE, MINUTE))
                    .get("count")).isEqualTo(n(3));
        }
    }

    @Test
    void refusedRequestsNeitherGrowTheTableNorCallItAgain() {
        allow(READ, 3);
        assertLimited(READ, 60);
        int before = calls.get();
        for (int i = 0; i < 100; i++) {
            assertLimited(READ, 60);
        }
        assertThat(calls).hasValue(before);
        assertThat(stored(READ, Period.MINUTE, MINUTE).get("count")).isEqualTo(n(3));

        // 새 서버는 표에서 한 번 확인한 뒤 기억한다.
        RequestLimiter restarted = server();
        assertLimited(restarted, READ, 60);
        assertLimited(restarted, READ, 60);
        assertThat(calls).hasValue(before + 1);
    }

    @Test
    void requestsThatCannotBeCountedAreNotAllowed() {
        RequestLimiter silent = limiter((operation, request, engine) -> {
            throw ApiCallTimeoutException.create(2_000);
        });
        assertUnavailable(silent, READ);
        // 응답만 잃은 경우에도 통과시키지 않는다. 횟수는 이미 늘었다.
        RequestLimiter lost = limiter((operation, request, engine) -> {
            engine.call();
            throw ApiCallTimeoutException.create(2_000);
        });
        assertUnavailable(lost, READ);
        assertThat(stored(READ, Period.MINUTE, MINUTE).get("count")).isEqualTo(n(1));

        assertUnavailable(new DynamoRequestLimiter(LocalDocumentHubTable.CLIENT, "no-such-table", LIMITS, clock), READ);
        // 하루 횟수만 세지 못해도 마찬가지다.
        RequestLimiter noDay = limiter((operation, request, engine) -> {
            if (((UpdateItemRequest) request).key().get("sk").s().startsWith("DAY#")) {
                throw ApiCallTimeoutException.create(2_000);
            }
            return engine.call();
        });
        assertUnavailable(noDay, WEB_WRITE);
        // 깨진 기록을 0으로 보지 않는다.
        LocalDocumentHubTable.set(DocumentHubItems.requestCountKey(account, READ, Period.MINUTE, MINUTE), "count",
                s("many"));
        assertUnavailable(limiter, READ);
    }

    @Test
    void everyCallHasATimeLimit() {
        limiter((operation, request, engine) -> {
            assertThat(((UpdateItemRequest) request).overrideConfiguration().orElseThrow().apiCallTimeout())
                    .hasValueSatisfying(timeout -> assertThat(timeout).hasSeconds(2));
            return engine.call();
        }).acquire(account, WEB_WRITE);
        assertThat(stored(WEB_WRITE, Period.DAY, DAY)).isNotEmpty();
    }

    @Test
    void defaultsMatchTheContract() {
        assertThat(RequestLimits.APPROVED_CEILING).isEqualTo(new RequestLimits(60, 20, 500, 10, 100, 10, 100, 5, 20));
        assertThatThrownBy(() -> new RequestLimits(60, 20, 0, 10, 100, 10, 100, 5, 20))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 도우미 ----

    private RequestLimiter server() {
        return limiter((operation, request, engine) -> {
            calls.incrementAndGet();
            return engine.call();
        });
    }

    private RequestLimiter limiter(LocalDocumentHubTable.Around around) {
        return new DynamoRequestLimiter(LocalDocumentHubTable.around(around), LocalDocumentHubTable.NAME, LIMITS, clock);
    }

    private void allow(RequestKind kind, int times) {
        for (int i = 0; i < times; i++) {
            limiter.acquire(account, kind);
        }
    }

    private void assertLimited(RequestKind kind, long retryAfterSeconds) {
        assertLimited(limiter, kind, retryAfterSeconds);
    }

    private void assertLimited(RequestLimiter target, RequestKind kind, long retryAfterSeconds) {
        assertThatThrownBy(() -> target.acquire(account, kind)).isInstanceOfSatisfying(
                RequestLimitExceededException.class,
                limited -> assertThat(limited.retryAfterSeconds()).isEqualTo(retryAfterSeconds));
    }

    private void assertUnavailable(RequestLimiter target, RequestKind kind) {
        assertThatThrownBy(() -> target.acquire(account, kind)).isInstanceOfSatisfying(DocumentHubException.class,
                failure -> assertThat(failure.code()).isEqualTo(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE));
    }

    private Map<String, AttributeValue> stored(RequestKind kind, Period period, long startsAt) {
        return LocalDocumentHubTable.get(DocumentHubItems.requestCountKey(account, kind, period, startsAt));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }

    private static final class SettableClock extends Clock {

        private volatile Instant now = START;

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
