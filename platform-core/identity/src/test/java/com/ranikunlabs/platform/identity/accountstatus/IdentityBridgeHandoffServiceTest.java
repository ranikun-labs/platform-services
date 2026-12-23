package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentCaptor.forClass;

class IdentityBridgeHandoffServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 45L;
    private static final String BINDING = "a".repeat(64);
    private static final String INTERACTION = "interaction-uid-0001";
    private static final String TOKEN = "t".repeat(43);
    /** Lowercase hex SHA-256 of the presented Bearer token (RPL-447). Core passes only this hash, never the raw token. */
    private static final String BEARER = "1".repeat(64);

    private static final LoginEvidence LOGIN = LoginEvidence.password(NOW, INTERACTION, "login-ref");
    private final UUID account = UUID.randomUUID();
    private AccountStatusMirrorPort mirror;
    private IdentityHandoffStorePort store;
    private ConsentConfirmTokenPort tokens;
    private Clock clock;
    private IdentityBridgeHandoffService service;

    @BeforeEach
    void setUp() {
        mirror = mock(AccountStatusMirrorPort.class);
        store = mock(IdentityHandoffStorePort.class);
        tokens = mock(ConsentConfirmTokenPort.class);
        clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        service = new IdentityBridgeHandoffService(mirror, store, tokens, clock, SKEW, new SecureRandom(), false);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(store.putIfAbsent(any())).thenReturn(true);
        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.CONSUMED);
    }

    private HandoffGrant confirm() {
        return service.createHandoff(account, "client-42", INTERACTION, BINDING, TOKEN, BEARER, "read write", LOGIN, NOW);
    }

    private Reason refusedReason(Runnable call) {
        try {
            call.run();
        } catch (HandoffFailureException refused) {
            return refused.reason();
        }
        throw new AssertionError("expected a refusal");
    }

    @Test
    void devAiNotExactlyGrantedIsRefusedBeforeTokenOrWrite() {
        for (String value : new String[] {null, "REVOKED", "", "granted"}) {
            when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, value)));
            assertThatThrownBy(this::confirm)
                    .isInstanceOfSatisfying(HandoffFailureException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.DEV_AI_NOT_GRANTED));
        }
        verifyNoInteractions(tokens, store);
    }

    @Test
    void consentedAtIsTheCoreServerClockNotAClientValue() {
        confirm();

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();
        assertThat(record.consentedAt()).isEqualTo(NOW);
        assertThat(record.createdAt()).isEqualTo(NOW);
        assertThat(record.expiresAt()).isEqualTo(NOW + 60);
        assertThat(record.clientId()).isEqualTo("client-42");
        assertThat(record.interactionUid()).isEqualTo(INTERACTION);
        assertThat(record.purpose()).isEqualTo("login_bridge");
        assertThat(record.disconnectKey()).isNull();
    }

    @Test
    void theTokenIsConsumedBoundToTheAccountClientAndInteraction() {
        confirm();

        var captor = forClass(ConsentConfirmTokenPort.Claim.class);
        verify(tokens).consume(captor.capture());
        ConsentConfirmTokenPort.Claim claim = captor.getValue();
        assertThat(claim.accountId()).isEqualTo(account);
        assertThat(claim.clientId()).isEqualTo("client-42");
        assertThat(claim.interactionUid()).isEqualTo(INTERACTION);
        assertThat(claim.rawToken()).isEqualTo(TOKEN);
        assertThat(claim.toString()).doesNotContain(TOKEN);
    }

    @Test
    void invalidTokenIsRefusedWithoutAnyWrite() {
        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.INVALID);
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verifyNoInteractions(store);
    }

    @Test
    void expiredTokenIsRefusedWithoutAnyWrite() {
        when(tokens.consume(any())).thenReturn(ConsentConfirmTokenPort.Outcome.EXPIRED);
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.CONSENT_TOKEN_EXPIRED);
        verifyNoInteractions(store);
    }

    @Test
    void missingTokenIsRefusedBeforeMirrorOrTokenCheck() {
        assertThat(refusedReason(() -> service.createHandoff(account, "client", INTERACTION, BINDING, null, BEARER, "read write", LOGIN, NOW)))
                .isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        assertThat(refusedReason(() -> service.createHandoff(account, "client", INTERACTION, BINDING, "", BEARER, "read write", LOGIN, NOW)))
                .isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verifyNoInteractions(mirror, tokens, store);
    }

    @Test
    void defaultTokenPortRefusesEveryTokenSoNoHandoffIsCreated() {
        var defaultService = new IdentityBridgeHandoffService(mirror, store, clock, SKEW, new SecureRandom());
        assertThat(refusedReason(() -> defaultService.createHandoff(account, "client", INTERACTION, BINDING, TOKEN, BEARER, "read write", LOGIN, NOW)))
                .isEqualTo(Reason.CONSENT_TOKEN_INVALID);
        verifyNoInteractions(store);
    }

    @Test
    void loginBridgeHasNoSeparateConsentFlagOrGenerationField() {
        confirm();
        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        assertThat(captor.getValue().toString()).doesNotContain(TOKEN, BINDING);
    }

    static java.util.stream.Stream<String> malformedBindings() {
        return java.util.stream.Stream.of(
                "",
                "A".repeat(64),
                "a".repeat(63),
                "a".repeat(65),
                "g".repeat(64),
                "a".repeat(63) + " ");
    }

    @ParameterizedTest
    @MethodSource("malformedBindings")
    void bindingMustBeLowercaseSha256Hex(String binding) {
        assertThatThrownBy(() -> service.createHandoff(account, "client", INTERACTION, binding, TOKEN, BEARER, "read write", LOGIN, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_BINDING));
        verifyNoInteractions(mirror, tokens, store);
    }

    static java.util.stream.Stream<String> malformedInteractions() {
        return java.util.stream.Stream.of("", "has space", "x".repeat(129), "uidé", "\u0000bad");
    }

    @ParameterizedTest
    @MethodSource("malformedInteractions")
    void interactionUidMustBeBoundedPrintableAscii(String interaction) {
        assertThat(refusedReason(() -> service.createHandoff(account, "client", interaction, BINDING, TOKEN, BEARER, "read write", LOGIN, NOW)))
                .isEqualTo(Reason.INVALID_INTERACTION);
        verifyNoInteractions(mirror, tokens, store);
    }

    @Test
    void blankClientIsRefusedBeforeAnyStorageCall() {
        assertThatThrownBy(() -> service.createHandoff(account, " ", INTERACTION, BINDING, TOKEN, BEARER, "read write", LOGIN, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_CLIENT));
        verifyNoInteractions(mirror, tokens, store);
    }

    @Test
    void missingRowAndNonActiveStatusAreRefused() {
        when(mirror.read(account)).thenReturn(Optional.empty());
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE);

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 2, NOW, NOW)));
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE);
        verifyNoInteractions(tokens, store);
    }

    @Test
    void mirrorReadFailureIsFailClosedAndNeverWritesHandoff() {
        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));

        assertThatThrownBy(this::confirm).isInstanceOf(AccountStatusStoreException.class);
        verifyNoInteractions(tokens, store);
    }

    @Test
    void successStoresOnlyTheHashAndReturnsTheRawNonceOnce() throws Exception {
        HandoffGrant grant = confirm();

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();

        assertThat(grant.expiresAt()).isEqualTo(NOW + 60);
        assertThat(record.ttl()).isEqualTo(NOW + 60 + SKEW);
        assertThat(record.bindingHash()).isEqualTo(BINDING);
        assertThat(record.accountId()).isEqualTo(account);

        byte[] decoded = Base64.getUrlDecoder().decode(grant.nonce());
        assertThat(decoded.length * 8).isEqualTo(256);
        String expectedHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(grant.nonce().getBytes(StandardCharsets.UTF_8)));
        assertThat(record.nonceHash()).isEqualTo(expectedHash);
        assertThat(record.toString()).doesNotContain(grant.nonce());
    }

    @Test
    void grantToStringMasksTheNonce() {
        HandoffGrant grant = new HandoffGrant("secret-nonce-value", NOW + 60);
        assertThat(grant.toString()).doesNotContain("secret-nonce-value");
    }

    @Test
    void nonceHashCollisionIsReportedAsAConditionFailure() {
        when(store.putIfAbsent(any())).thenReturn(false);
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.NONCE_COLLISION);
    }

    @Test
    void handoffStorageFailureSurfacesAsStoreFailure() {
        doThrow(new AccountStatusStoreException("write failed", null)).when(store).putIfAbsent(any());
        // The token was consumed before the write, so a write failure is a server failure (RPL-447 F5), not a 503.
        assertThat(refusedReason(this::confirm)).isEqualTo(Reason.HANDOFF_STORE_FAILED);
        verify(tokens).consume(any());
    }
}
