package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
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
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentCaptor.forClass;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Core side of the disconnect handoff (contract §10.2.b, RPL-464). The consume side is the OAuth Lambda. */
class DisconnectHandoffServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 45L;
    private static final String BINDING = "c".repeat(64);
    private static final String KEY = "disconnect-key-0001";
    private static final String UID = "interaction-uid-0001";

    private final UUID account = UUID.randomUUID();
    private AccountStatusMirrorPort mirror;
    private IdentityHandoffStorePort store;
    private IdentityBridgeHandoffService enabled;

    @BeforeEach
    void setUp() {
        mirror = mock(AccountStatusMirrorPort.class);
        store = mock(IdentityHandoffStorePort.class);
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        enabled = new IdentityBridgeHandoffService(mirror, store, clock, SKEW, new SecureRandom(), true);
        // Dev AI access is deliberately absent: a user must still be able to disconnect.
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, null)));
        when(store.putIfAbsent(any())).thenReturn(true);
    }

    @Test
    void featureSwitchIsOffByDefaultAndRefusesBeforeAnyRead() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        var off = new IdentityBridgeHandoffService(mirror, store, clock, SKEW, new SecureRandom());

        assertThatThrownBy(() -> off.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.DISCONNECT_DISABLED));
        verifyNoInteractions(mirror, store);
    }

    @Test
    void disconnectRecordBindsAccountClientKeyBindingAndInteractionWithoutConsent() throws Exception {
        HandoffGrant grant = enabled.createDisconnectHandoff(account, "client-42", KEY, BINDING, UID, LoginEvidence.NONE);

        var captor = forClass(HandoffRecord.class);
        verify(store).putIfAbsent(captor.capture());
        HandoffRecord record = captor.getValue();
        assertThat(record.purpose()).isEqualTo("disconnect");
        assertThat(record.accountId()).isEqualTo(account);
        assertThat(record.clientId()).isEqualTo("client-42");
        assertThat(record.disconnectKey()).isEqualTo(KEY);
        assertThat(record.bindingHash()).isEqualTo(BINDING);
        assertThat(record.interactionUid()).isEqualTo(UID);
        assertThat(record.consentedAt()).isZero();
        // Short lifetime, hash-only nonce.
        assertThat(record.expiresAt()).isEqualTo(NOW + 60);
        assertThat(record.ttl()).isEqualTo(NOW + 60 + SKEW);
        assertThat(grant.expiresAt()).isEqualTo(NOW + 60);
        String expectedHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(grant.nonce().getBytes(StandardCharsets.UTF_8)));
        assertThat(record.nonceHash()).isEqualTo(expectedHash);
        assertThat(record.toString()).doesNotContain(grant.nonce());
    }

    static Stream<String> badKeys() {
        return Stream.of(null, "", " ", "has space", "tab\tkey", "key\nline", "한글키", "k".repeat(129));
    }

    static Stream<String> badUids() {
        return Stream.of(null, "", " ", "has space", "u".repeat(129));
    }

    static Stream<String> badBindings() {
        return Stream.of(null, "", "C".repeat(64), "c".repeat(63), "c".repeat(65), "z".repeat(64));
    }

    @ParameterizedTest
    @MethodSource("badKeys")
    void missingOrMalformedDisconnectKeyIsRefusedBeforeAnyStorageCall(String key) {
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", key, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_DISCONNECT_KEY));
        verifyNoInteractions(mirror, store);
    }

    @ParameterizedTest
    @MethodSource("badUids")
    void missingOrMalformedInteractionIsRefused(String uid) {
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, uid, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_INTERACTION));
        verifyNoInteractions(mirror, store);
    }

    @ParameterizedTest
    @MethodSource("badBindings")
    void bindingHashMustBeLowercaseSha256Hex(String binding) {
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, binding, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_BINDING));
        verifyNoInteractions(mirror, store);
    }

    @Test
    void blankClientIsRefused() {
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, " ", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_CLIENT));
        verifyNoInteractions(mirror, store);
    }

    @Test
    void nonActiveOrMissingAccountsAreRefusedAndMirrorFailureFailsClosed() {
        when(mirror.read(account)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE));

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 2, NOW, NOW)));
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE));

        when(mirror.read(account)).thenThrow(new AccountStatusStoreException("throttled", null));
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOf(AccountStatusStoreException.class);
        verifyNoInteractions(store);
    }

    @Test
    void nonceCollisionIsReported() {
        when(store.putIfAbsent(any())).thenReturn(false);
        assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.NONE))
                .isInstanceOfSatisfying(HandoffFailureException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.NONCE_COLLISION));
    }

    /** Google 로그인은 콜백을 끝낸 지 600초 안에만 해제할 수 있다(M-T55). 비밀번호 로그인에는 이 조건이 없다. */
    @Test
    void aGoogleLoginMustHaveCompletedWithinTheLastTenMinutes() {
        long now = NOW;
        for (long ok : new long[] {now, now - 600, now + 10}) {
            assertThat(enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.google(ok, null, "r"))).isNotNull();
        }
        for (Long bad : new Long[] {now - 601, now + 11, null}) {
            var login = new LoginEvidence(LoginEvidence.GOOGLE, now, UID, "r", bad);
            assertThatThrownBy(() -> enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, login))
                    .isInstanceOfSatisfying(HandoffFailureException.class,
                            e -> assertThat(e.reason()).isEqualTo(HandoffFailureException.Reason.RECENT_LOGIN_REQUIRED));
        }
        assertThat(enabled.createDisconnectHandoff(account, "client", KEY, BINDING, UID, LoginEvidence.password(now - 1700, null, "r"))).isNotNull();
    }
}
