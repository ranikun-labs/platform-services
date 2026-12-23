package com.ranikunlabs.platform.identity.adapter.redis;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RPL-447 Bearer binding for the G4 confirm token. The token is bound to accountId, the SHA-256 of the presented
 * Bearer access token, interactionUid, and clientId. These tests use an in-memory stand-in for the Redis
 * {@code SET NX EX} and {@code GETDEL} calls, so they run without Docker. The Valkey integration test covers the
 * real server.
 */
class ConsentTokenBearerBindingTest {

    private static final long NOW = 1_800_000_000L;
    private static final String BINDING = "a".repeat(64);
    private static final String INTERACTION = "interaction-uid-0001";
    private static final String CLIENT = "client-42";
    private static final String ACCESS_TOKEN_1 = "access-token-before-refresh";
    private static final String ACCESS_TOKEN_2 = "access-token-after-refresh";

    private static final LoginEvidence LOGIN = LoginEvidence.password(NOW, INTERACTION, "login-ref");
    private final UUID account = UUID.randomUUID();
    private final Map<String, String> redisValues = new HashMap<>();
    private IdentityHandoffStorePort handoffStore;
    private AccountStatusMirrorPort mirror;
    private RedisConsentConfirmTokenAdapter adapter;
    private IdentityBridgeHandoffService service;

    @BeforeEach
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            String key = call.getArgument(0);
            if (redisValues.containsKey(key)) {
                return false;
            }
            redisValues.put(key, call.getArgument(1));
            return true;
        });
        when(ops.getAndDelete(anyString())).thenAnswer(call -> redisValues.remove(call.getArgument(0)));

        adapter = new RedisConsentConfirmTokenAdapter(redis, new SecureRandom(), Duration.ofSeconds(300));
        handoffStore = mock(IdentityHandoffStorePort.class);
        mirror = mock(AccountStatusMirrorPort.class);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        service = new IdentityBridgeHandoffService(mirror, handoffStore, adapter, adapter, clock, 45L, new SecureRandom(), false);
    }

    /** Test stand-in for the hash the controllers compute from the Authorization header. */
    private static String bearerHash(String accessToken) {
        try {
            return java.util.HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Reason confirmReason(String token, String accessToken) {
        try {
            service.createHandoff(account, CLIENT, INTERACTION, BINDING, token, bearerHash(accessToken), "read write", LOGIN, NOW);
        } catch (HandoffFailureException refused) {
            return refused.reason();
        }
        throw new AssertionError("expected a refusal");
    }

    @Test
    void aDifferentBearerOfTheSameAccountIsRefusedWritesNoHandoffAndBurnsTheToken() {
        String token = service.issueConsentToken(account, CLIENT, INTERACTION, bearerHash(ACCESS_TOKEN_1), "read write", LOGIN);

        assertThat(confirmReason(token, ACCESS_TOKEN_2)).isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verify(handoffStore, never()).putIfAbsent(any());

        // The mismatch consumed the token, so the right Bearer cannot use it afterwards either.
        assertThat(confirmReason(token, ACCESS_TOKEN_1)).isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verify(handoffStore, never()).putIfAbsent(any());
    }

    @Test
    void aRefreshedAccessTokenMakesTheIssuedConfirmTokenFailClosed() {
        // The consent screen got its token under ACCESS_TOKEN_1. A refresh then changed the Bearer to ACCESS_TOKEN_2.
        // The user must reopen the consent screen to receive a new token. This is the intended fail-closed flow.
        String token = service.issueConsentToken(account, CLIENT, INTERACTION, bearerHash(ACCESS_TOKEN_1), "read write", LOGIN);

        assertThat(confirmReason(token, ACCESS_TOKEN_2)).isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verify(handoffStore, never()).putIfAbsent(any());
    }

    @Test
    void theSameBearerConsumesTheTokenOnceAndWritesOneHandoff() {
        when(handoffStore.putIfAbsent(any())).thenReturn(true);
        String token = service.issueConsentToken(account, CLIENT, INTERACTION, bearerHash(ACCESS_TOKEN_1), "read write", LOGIN);

        service.createHandoff(account, CLIENT, INTERACTION, BINDING, token, bearerHash(ACCESS_TOKEN_1), "read write", LOGIN, NOW);

        verify(handoffStore).putIfAbsent(any());
        assertThat(confirmReason(token, ACCESS_TOKEN_1)).isEqualTo(Reason.CONSENT_TOKEN_INVALID);
    }

    @Test
    void theStoreHoldsOnlyHashesAndNeverTheRawBearerOrToken() {
        String token = service.issueConsentToken(account, CLIENT, INTERACTION, bearerHash(ACCESS_TOKEN_1), "read write", LOGIN);

        for (Map.Entry<String, String> entry : redisValues.entrySet()) {
            assertThat(entry.getKey()).doesNotContain(token).doesNotContain(ACCESS_TOKEN_1);
            assertThat(entry.getValue()).doesNotContain(token).doesNotContain(ACCESS_TOKEN_1);
        }
    }

    @Test
    void theAdapterRejectsAClaimWithAnotherBearerHash() {
        String token = adapter.issue(account, CLIENT, INTERACTION, bearerHash(ACCESS_TOKEN_1), "read write");

        assertThat(adapter.consume(new ConsentConfirmTokenPort.Claim(token, account, CLIENT, INTERACTION,
                bearerHash(ACCESS_TOKEN_2), "read write", com.ranikunlabs.platform.identity.core.LoginEvidence.password(1_800_000_000L, "interaction", "r")))).isEqualTo(ConsentConfirmTokenPort.Outcome.INVALID);
    }
}
