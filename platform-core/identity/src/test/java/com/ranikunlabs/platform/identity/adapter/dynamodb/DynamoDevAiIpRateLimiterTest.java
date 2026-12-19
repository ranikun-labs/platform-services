package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamoDevAiIpRateLimiterTest {

    private static final long WINDOW_START = 1_800_000_000L - (1_800_000_000L % 60);

    private final InMemoryDynamoDb dynamo = new InMemoryDynamoDb(Map.of("identity", List.of("pk", "sk")));

    private static EmailIndexKeyProvider keys() {
        return new EmailIndexKeyProvider() {
            @Override
            public String keyId() {
                return "test-key";
            }

            @Override
            public byte[] hmacKey() {
                return "0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
        };
    }

    private DynamoDevAiIpRateLimiter limiter(DynamoDbClient client, long epochSecond) {
        return new DynamoDevAiIpRateLimiter(client, "identity",
                Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC), keys());
    }

    @Test
    void allowsUpToLimitThenRejectsWithRetryAfterToWindowEnd() {
        DevAiIpRateLimiter rl = limiter(dynamo, WINDOW_START + 10);

        for (int i = 0; i < 5; i++) {
            assertThat(rl.check("login", "203.0.113.7", 5, 60).allowed()).isTrue();
        }
        DevAiIpRateLimiter.Decision over = rl.check("login", "203.0.113.7", 5, 60);
        assertThat(over.allowed()).isFalse();
        assertThat(over.retryAfterSeconds()).isEqualTo(50);
    }

    @Test
    void rejectedRequestsDoNotIncrementTheCounterPastTheLimit() {
        DevAiIpRateLimiter rl = limiter(dynamo, WINDOW_START + 1);
        for (int i = 0; i < 20; i++) {
            rl.check("login", "203.0.113.7", 2, 60);
        }
        // 한도 2 뒤의 거부는 카운터를 올리지 않는다. 다음 창에서 바로 새 한도가 생긴다.
        DevAiIpRateLimiter nextWindow = limiter(dynamo, WINDOW_START + 61);
        assertThat(nextWindow.check("login", "203.0.113.7", 2, 60).allowed()).isTrue();
        assertThat(nextWindow.check("login", "203.0.113.7", 2, 60).allowed()).isTrue();
        assertThat(nextWindow.check("login", "203.0.113.7", 2, 60).allowed()).isFalse();
    }

    @Test
    void windowBoundaryResetsTheCounter() {
        limiter(dynamo, WINDOW_START + 59).check("login", "198.51.100.1", 1, 60);
        assertThat(limiter(dynamo, WINDOW_START + 59).check("login", "198.51.100.1", 1, 60).allowed()).isFalse();
        assertThat(limiter(dynamo, WINDOW_START + 60).check("login", "198.51.100.1", 1, 60).allowed()).isTrue();
    }

    @Test
    void bucketsAndIpv4AddressesAreSeparate() {
        DevAiIpRateLimiter rl = limiter(dynamo, WINDOW_START + 5);
        assertThat(rl.check("login", "203.0.113.7", 1, 60).allowed()).isTrue();
        assertThat(rl.check("login", "203.0.113.7", 1, 60).allowed()).isFalse();
        assertThat(rl.check("login", "203.0.113.8", 1, 60).allowed()).isTrue();
        assertThat(rl.check("signup", "203.0.113.7", 1, 60).allowed()).isTrue();
    }

    @Test
    void ipv6SharesOneSlashSixtyFourPrefix() {
        DynamoDevAiIpRateLimiter rl = limiter(dynamo, WINDOW_START + 5);
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix("2001:db8:1:2:aaaa:bbbb:cccc:dddd"))
                .isEqualTo(DynamoDevAiIpRateLimiter.canonicalPrefix("2001:db8:1:2:1111:2222:3333:4444"));
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix("2001:db8:1:3::1"))
                .isNotEqualTo(DynamoDevAiIpRateLimiter.canonicalPrefix("2001:db8:1:2::1"));

        assertThat(rl.check("login", "2001:db8:1:2:aaaa::1", 1, 60).allowed()).isTrue();
        assertThat(rl.check("login", "2001:db8:1:2:bbbb::9", 1, 60).allowed()).isFalse();
    }

    @Test
    void unreadableAddressesShareOneUnknownBucketWithoutDnsLookup() {
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix(null)).isEqualTo("unknown");
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix("example.com")).isEqualTo("unknown");
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix("fe80::1%eth0")).isEqualTo("unknown");
        assertThat(DynamoDevAiIpRateLimiter.canonicalPrefix("::ffff:203.0.113.7")).isEqualTo("v4:203.0.113.7");
    }

    @Test
    void storedKeysNeverContainTheRawAddress() {
        limiter(dynamo, WINDOW_START + 5).check("login", "203.0.113.77", 5, 60);
        String key = limiter(dynamo, WINDOW_START + 5).ipKey("203.0.113.77");
        assertThat(key).doesNotContain("203.0.113.77").hasSize(64);
    }

    @Test
    void concurrentRequestsFromOneAddressNeverExceedTheLimit() throws Exception {
        DevAiIpRateLimiter rl = limiter(dynamo, WINDOW_START + 5);
        int limit = 5;
        int requests = 50;
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        try {
            java.util.List<Future<Object>> futures = IntStream.range(0, requests).mapToObj(i -> pool.submit(() -> {
                start.await();
                if (rl.check("login", "203.0.113.50", limit, 60).allowed()) {
                    allowed.incrementAndGet();
                }
                return null;
            })).toList();
            start.countDown();
            for (Future<Object> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(allowed.get()).isEqualTo(limit);
    }

    @Test
    void storageFailureIsRethrownNotTurnedIntoAllow() {
        DynamoDbClient broken = (DynamoDbClient) java.lang.reflect.Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(), new Class<?>[] {DynamoDbClient.class},
                (proxy, method, args) -> {
                    throw new IllegalStateException("storage down");
                });
        assertThatThrownBy(() -> limiter(broken, WINDOW_START + 5).check("login", "203.0.113.7", 5, 60))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void allowAllNeverRejects() {
        for (int i = 0; i < 100; i++) {
            assertThat(DevAiIpRateLimiter.ALLOW_ALL.check("login", "203.0.113.7", 1, 60).allowed()).isTrue();
        }
    }
}
