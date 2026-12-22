package com.ranikunlabs.platform.identity.adapter.redis;

import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort.Claim;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort.Outcome;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The G4 consent confirmation token store against a real Valkey server (RPL-447). It proves the hash-only key,
 * the 300-second TTL, the single-use GETDEL consume, the binding check, and fail-closed behaviour when Redis is down.
 */
class RedisConsentConfirmTokenAdapterIntegrationTest {

    private static final String BEARER = "2".repeat(64);

    private static final GenericContainer<?> VALKEY =
            new GenericContainer<>(DockerImageName.parse(
                    "valkey/valkey:9.1.2-alpine@sha256:48332870af354a799964c0012ae1194a0bf2bf894eb508f945810596dc2d8d11"))
                    .withExposedPorts(6379);

    static {
        VALKEY.start();
    }

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redisTemplate;
    private RedisConsentConfirmTokenAdapter adapter;
    private final UUID account = UUID.randomUUID();

    @BeforeAll
    static void verifyContainerRunning() {
        assertThat(VALKEY.isRunning()).isTrue();
    }

    @AfterAll
    static void stopValkey() {
        VALKEY.stop();
    }

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
        adapter = new RedisConsentConfirmTokenAdapter(redisTemplate, new SecureRandom(), Duration.ofSeconds(300));
    }

    @AfterEach
    void tearDown() {
        connectionFactory.destroy();
    }

    private static Claim claim(String token, UUID account, String client, String interaction) {
        return new Claim(token, account, client, interaction, BEARER, "read write", com.ranikunlabs.platform.identity.core.LoginEvidence.password(1_800_000_000L, "interaction", "r"));
    }

    @Test
    void issuedTokenIsStoredOnlyAsAHashWithThe300SecondTtl() {
        String token = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");

        assertThat(token).hasSize(43).matches("^[A-Za-z0-9_-]+$");
        assertThat(redisTemplate.hasKey("devai:consent:" + sha256Hex(token))).isTrue();
        assertThat(redisTemplate.hasKey("devai:consent:" + token)).isFalse();
        Long ttl = redisTemplate.getExpire("devai:consent:" + sha256Hex(token));
        assertThat(ttl).isBetween(290L, 300L);

        Set<String> keys = redisTemplate.keys("devai:consent:*");
        assertThat(keys).isNotEmpty();
        for (String key : keys) {
            assertThat(key).doesNotContain(token);
            assertThat(redisTemplate.opsForValue().get(key)).doesNotContain(token);
        }
    }

    @Test
    void matchingBindingConsumesOnceAndAReplayIsInvalid() {
        String token = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");

        assertThat(adapter.consume(claim(token, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.CONSUMED);
        assertThat(adapter.consume(claim(token, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
    }

    @Test
    void aMismatchedBindingIsInvalidAndBurnsTheToken() {
        String interactionToken = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");
        assertThat(adapter.consume(claim(interactionToken, account, "client-42", "interaction-uid-9999")))
                .isEqualTo(Outcome.INVALID);
        assertThat(adapter.consume(claim(interactionToken, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);

        String clientToken = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");
        assertThat(adapter.consume(claim(clientToken, account, "client-99", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
        assertThat(adapter.consume(claim(clientToken, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);

        String sessionToken = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");
        assertThat(adapter.consume(claim(sessionToken, UUID.randomUUID(), "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
        assertThat(adapter.consume(claim(sessionToken, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
    }

    @Test
    void anAbsentOrForgedTokenIsInvalid() {
        assertThat(adapter.consume(claim("never-issued-token", account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
    }

    @Test
    void anExpiredTokenIsInvalidBecauseItsKeyIsGone() throws InterruptedException {
        RedisConsentConfirmTokenAdapter shortLived =
                new RedisConsentConfirmTokenAdapter(redisTemplate, new SecureRandom(), Duration.ofSeconds(1));
        String token = shortLived.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");

        Thread.sleep(1_500L);

        assertThat(shortLived.consume(claim(token, account, "client-42", "interaction-uid-0001")))
                .isEqualTo(Outcome.INVALID);
    }

    @Test
    void concurrentConsumesOfOneTokenLetExactlyOneSucceed() throws Exception {
        String token = adapter.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write");
        int contenders = 16;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Outcome>> results = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                Callable<Outcome> consume = () -> {
                    start.await();
                    return adapter.consume(claim(token, account, "client-42", "interaction-uid-0001"));
                };
                results.add(pool.submit(consume));
            }
            start.countDown();
            long consumed = 0;
            long invalid = 0;
            for (Future<Outcome> result : results) {
                Outcome outcome = result.get();
                if (outcome == Outcome.CONSUMED) {
                    consumed++;
                } else if (outcome == Outcome.INVALID) {
                    invalid++;
                }
            }
            assertThat(consumed).isEqualTo(1L);
            assertThat(invalid).isEqualTo(contenders - 1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void redisDownFailsClosedForIssueAndConsume() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        LettuceConnectionFactory deadFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", closedPort));
        deadFactory.afterPropertiesSet();
        try {
            StringRedisTemplate deadTemplate = new StringRedisTemplate(deadFactory);
            deadTemplate.afterPropertiesSet();
            RedisConsentConfirmTokenAdapter dead =
                    new RedisConsentConfirmTokenAdapter(deadTemplate, new SecureRandom(), Duration.ofSeconds(300));

            assertThatThrownBy(() -> dead.issue(account, "client-42", "interaction-uid-0001", BEARER, "read write"))
                    .isInstanceOf(ConsentConfirmTokenStoreUnavailableException.class);
            assertThatThrownBy(() -> dead.consume(claim("any-token", account, "client-42", "interaction-uid-0001")))
                    .isInstanceOf(ConsentConfirmTokenStoreUnavailableException.class);
        } finally {
            deadFactory.destroy();
        }
    }

    @Test
    void nonPositiveTtlIsRejectedAtConstruction() {
        assertThatThrownBy(() -> new RedisConsentConfirmTokenAdapter(redisTemplate, new SecureRandom(), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
