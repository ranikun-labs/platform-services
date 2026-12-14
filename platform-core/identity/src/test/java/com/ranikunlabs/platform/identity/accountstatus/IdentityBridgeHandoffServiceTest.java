package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffGrant;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffRecord;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentCaptor.forClass;

class IdentityBridgeHandoffServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 45L;
    private static final String BINDING = "a".repeat(64);

    private final UUID account = UUID.randomUUID();
    private AccountStatusMirrorPort mirror;
    private IdentityHandoffStorePort store;
    private IdentityBridgeHandoffService service;

    @BeforeEach
    void setUp() {
        mirror = mock(AccountStatusMirrorPort.class);
        store = mock(IdentityHandoffStorePort.class);
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        service = new IdentityBridgeHandoffService(mirror, store, clock, SKEW, new SecureRandom());
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
        when(store.putIfAbsent(any())).thenReturn(true);
    }

    @Test
    void devAiNotExactlyGrantedIsRefusedBeforeAnyWrite() {
        for (String value : new String[] {null, "REVOKED", "", "granted"}) {
            when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, value)));
            assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                    .isInstanceOfSatisfying(HandoffFailureException.class,
                            e -> assertThat(e.reason()).isEqualTo(Reason.DEV_AI_NOT_GRANTED));
        }
        verifyNoInteractions(store);
    }

    @Test
    void recordCarriesConsentTimeAndClientIdWithoutRawNonce() {
        service.createHandoff(account, "client-42", BINDING, true, NOW);

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        assertThat(captor.getValue().consentedAt()).isEqualTo(NOW);
        assertThat(captor.getValue().clientId()).isEqualTo("client-42");
        assertThat(captor.getValue().purpose()).isEqualTo("login_bridge");
    }

    @Test
    void retryKeepsTheFirstConsentTimeInsteadOfTheRetryTime() {
        long firstConsent = NOW - 100;
        service.createHandoff(account, "client-42", BINDING, true, firstConsent);
        // The retry happens later on the same consent. It must not rewrite consentedAt.
        service.createHandoff(account, "client-42", BINDING, true, firstConsent);

        var captor = forClass(HandoffRecord.class);
        verify(store, times(2)).putIfAbsent(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(record -> assertThat(record.consentedAt()).isEqualTo(firstConsent));
    }

    @Test
    void loginBridgeKeepsItsShapeAndOnlyAddsThePurposeValue() {
        service.createHandoff(account, "client-42", BINDING, true, NOW);

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();
        assertThat(record.purpose()).isEqualTo("login_bridge");
        assertThat(record.consentedAt()).isEqualTo(NOW);
        assertThat(record.disconnectKey()).isNull();
        assertThat(record.interactionUid()).isNull();
    }

    @Test
    void withoutConsentNothingIsReadOrWritten() {
        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, false, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CONSENT_MISSING));
        verifyNoInteractions(mirror, store);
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
        assertThatThrownBy(() -> service.createHandoff(account, "client", binding, true, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_BINDING));
        verifyNoInteractions(mirror, store);
    }

    @Test
    void blankClientIsRefusedBeforeAnyStorageCall() {
        assertThatThrownBy(() -> service.createHandoff(account, " ", BINDING, true, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_CLIENT));
        verifyNoInteractions(mirror, store);
    }

    @Test
    void missingRowAndNonActiveStatusAreRefused() {
        when(mirror.read(account)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE));

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 2, NOW, NOW)));
        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE));
        verifyNoInteractions(store);
    }

    @Test
    void mirrorReadFailureIsFailClosedAndNeverWritesHandoff() {
        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));

        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                .isInstanceOf(AccountStatusStoreException.class);
        verifyNoInteractions(store);
    }

    @Test
    void successStoresOnlyTheHashAndReturnsTheRawNonceOnce() throws Exception {
        HandoffGrant grant = service.createHandoff(account, "client", BINDING, true, NOW);

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();

        assertThat(grant.expiresAt() - NOW).isLessThanOrEqualTo(60L).isPositive();
        assertThat(record.expiresAt()).isEqualTo(NOW + 60);
        assertThat(record.ttl()).isEqualTo(NOW + 60 + SKEW);
        assertThat(record.bindingHash()).isEqualTo(BINDING);
        assertThat(record.accountId()).isEqualTo(account);

        byte[] decoded = Base64.getUrlDecoder().decode(grant.nonce());
        assertThat(decoded.length * 8).isGreaterThanOrEqualTo(128);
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

        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                .isInstanceOfSatisfying(HandoffFailureException.class, e -> assertThat(e.reason()).isEqualTo(Reason.NONCE_COLLISION));
    }

    @Test
    void handoffStorageFailureSurfacesAsStoreFailure() {
        doThrow(new AccountStatusStoreException("write failed", null)).when(store).putIfAbsent(any());

        assertThatThrownBy(() -> service.createHandoff(account, "client", BINDING, true, NOW))
                .isInstanceOf(AccountStatusStoreException.class);
    }
}
