package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.handoff.IdentityBridgeHandoffService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenIssuePort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenPort;
import com.ranikunlabs.platform.identity.application.port.handoff.ConsentConfirmTokenStoreUnavailableException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException.Reason;
import com.ranikunlabs.platform.identity.application.port.handoff.IdentityHandoffStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Consent token issuance refusals and the fail-closed paths of the G4 token flow (RPL-447). */
class ConsentTokenIssuanceServiceTest {

    private static final String BEARER = "1".repeat(64);

    private static final long NOW = 1_800_000_000L;
    private static final String INTERACTION = "interaction-uid-0001";
    private static final String BINDING = "a".repeat(64);

    private static final LoginEvidence LOGIN = LoginEvidence.password(NOW, INTERACTION, "login-ref");
    private final UUID account = UUID.randomUUID();
    private AccountStatusMirrorPort mirror;
    private IdentityHandoffStorePort store;
    private ConsentConfirmTokenPort tokens;
    private ConsentConfirmTokenIssuePort issuer;
    private IdentityBridgeHandoffService service;

    @BeforeEach
    void setUp() {
        mirror = mock(AccountStatusMirrorPort.class);
        store = mock(IdentityHandoffStorePort.class);
        tokens = mock(ConsentConfirmTokenPort.class);
        issuer = mock(ConsentConfirmTokenIssuePort.class);
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        service = new IdentityBridgeHandoffService(mirror, store, tokens, issuer, clock, 45L, new SecureRandom(), false);
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED")));
    }

    private Reason refusedIssue(String clientId, String interactionUid) {
        try {
            service.issueConsentToken(account, clientId, interactionUid, BEARER, "read write", LOGIN);
        } catch (HandoffFailureException refused) {
            return refused.reason();
        }
        throw new AssertionError("expected a refusal");
    }

    @Test
    void issuesThroughThePortOnlyForAnActiveGrantedAccount() {
        when(issuer.issue(account, "client-42", INTERACTION, BEARER, "read write")).thenReturn("issued-token");

        assertThat(service.issueConsentToken(account, "client-42", INTERACTION, BEARER, "read write", LOGIN)).isEqualTo("issued-token");
        verify(issuer).issue(eq(account), eq("client-42"), eq(INTERACTION), eq(BEARER), eq("read write"));
    }

    @Test
    void refusesBeforeIssuingWhenAccountIsNotActiveOrNotGranted() {
        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.SUSPENDED, 1, null, null, "GRANTED")));
        assertThat(refusedIssue("client-42", INTERACTION)).isEqualTo(Reason.ACCOUNT_NOT_ACTIVE);

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, null)));
        assertThat(refusedIssue("client-42", INTERACTION)).isEqualTo(Reason.DEV_AI_NOT_GRANTED);

        when(mirror.read(account)).thenReturn(Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "REVOKED")));
        assertThat(refusedIssue("client-42", INTERACTION)).isEqualTo(Reason.DEV_AI_NOT_GRANTED);

        verifyNoInteractions(issuer);
    }

    @Test
    void refusesMalformedClientOrInteractionBeforeReadingTheMirror() {
        assertThat(refusedIssue(" ", INTERACTION)).isEqualTo(Reason.INVALID_CLIENT);
        assertThat(refusedIssue(null, INTERACTION)).isEqualTo(Reason.INVALID_CLIENT);
        assertThat(refusedIssue("client-42", "has space")).isEqualTo(Reason.INVALID_INTERACTION);
        assertThat(refusedIssue("client-42", null)).isEqualTo(Reason.INVALID_INTERACTION);

        verifyNoInteractions(issuer);
        verifyNoInteractions(mirror);
    }

    @Test
    void issuerFailureIsPropagatedAndNoHandoffIsWritten() {
        when(issuer.issue(any(), any(), any(), any(), any())).thenThrow(new ConsentConfirmTokenStoreUnavailableException("down", null));

        assertThatThrownBy(() -> service.issueConsentToken(account, "client-42", INTERACTION, BEARER, "read write", LOGIN))
                .isInstanceOf(ConsentConfirmTokenStoreUnavailableException.class);
        verifyNoInteractions(store);
    }

    @Test
    void confirmWithAnUnavailableTokenStoreWritesNoHandoff() {
        when(tokens.consume(any())).thenThrow(new ConsentConfirmTokenStoreUnavailableException("down", null));

        assertThatThrownBy(() -> service.createHandoff(account, "client-42", INTERACTION, BINDING, "t".repeat(43), BEARER, "read write", LOGIN, NOW))
                .isInstanceOf(ConsentConfirmTokenStoreUnavailableException.class);
        verify(store, never()).putIfAbsent(any());
    }

    @Test
    void defaultIssuerRefusesWithoutAnAdapterAndTheLifetimeIsThreeHundredSeconds() {
        IdentityBridgeHandoffService unwired = new IdentityBridgeHandoffService(mirror, store, tokens,
                Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), 45L, new SecureRandom(), false);

        assertThatThrownBy(() -> unwired.issueConsentToken(account, "client-42", INTERACTION, BEARER, "read write", LOGIN))
                .isInstanceOf(ConsentConfirmTokenStoreUnavailableException.class);
        assertThat(IdentityBridgeHandoffService.CONSENT_TOKEN_LIFETIME_SECONDS).isEqualTo(300L);
    }
}
