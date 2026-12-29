package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.DisconnectAccessPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Pending;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Google 신규 가입 확인의 고지 버전 검사(RPL-673). 재동의 경로는 고지 버전을 보지 않는다. */
class GoogleSignupNoticeVersionTest {

    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");
    private static final String COOKIE = "pending-cookie";

    private final GoogleSignupPendingPort pendings = mock(GoogleSignupPendingPort.class);
    private final GoogleAccountPort accounts = mock(GoogleAccountPort.class);
    private final TermsConsentPort consents = mock(TermsConsentPort.class);

    private GoogleSignupService service(String configuredNotice) {
        return new GoogleSignupService(pendings, accounts, consents,
                TermsCatalog.parse("1.0|2020-01-01|reagree;1.1|2020-02-01|notice", configuredNotice),
                mock(AccountStatusMirrorPort.class), mock(RevokePendingPort.class), mock(DevAiAccountDirectory.class),
                mock(DevAiSessionService.class), mock(DisconnectAccessPort.class), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Pending signupPending() {
        return new Pending(Kind.SIGNUP, "sub-1", "google@example.com", null, null, null, null, null,
                NOW.getEpochSecond(), NOW.getEpochSecond() + 600);
    }

    private Pending reagreementPending() {
        return new Pending(Kind.REAGREEMENT, null, null, UUID.randomUUID(), null, null, null, null,
                NOW.getEpochSecond(), NOW.getEpochSecond() + 600);
    }

    @Test
    void aSignupWithAMismatchedShownVersionCreatesNothing() {
        when(pendings.find(anyString(), anyLong())).thenReturn(java.util.Optional.of(signupPending()));

        var result = service("1.1").confirm(COOKIE, true, true, "1.1", "1.0");

        assertThat(result).isInstanceOf(GoogleSignupService.TermsChanged.class);
        verify(accounts, never()).confirmSignup(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void aSignupWithAMatchingShownVersionRecordsThatVersion() {
        when(pendings.find(anyString(), anyLong())).thenReturn(java.util.Optional.of(signupPending()));
        when(accounts.confirmSignup(any(), any(), any(), any(), anyLong(), any())).thenReturn(new GoogleAccountPort.PendingGone());

        service("1.1").confirm(COOKIE, true, true, "1.1", "1.1");

        ArgumentCaptor<TermsConsent> consent = ArgumentCaptor.forClass(TermsConsent.class);
        verify(accounts).confirmSignup(any(), any(), any(), any(), anyLong(), consent.capture());
        assertThat(consent.getValue().privacyNoticeVersion()).isEqualTo("1.1");
    }

    @Test
    void aSignupWithoutTheFieldIsTheLegacyOneZero() {
        when(pendings.find(anyString(), anyLong())).thenReturn(java.util.Optional.of(signupPending()));

        assertThat(service("1.1").confirm(COOKIE, true, true, "1.1")).isInstanceOf(GoogleSignupService.TermsChanged.class);
        verify(accounts, never()).confirmSignup(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void aReagreementIgnoresTheShownVersionAndRecordsTheConfiguredOne() {
        when(pendings.find(anyString(), anyLong())).thenReturn(java.util.Optional.of(reagreementPending()));
        when(pendings.confirmReagreement(any(), any(), anyLong(), any(), any(), anyLong()))
                .thenReturn(GoogleSignupPendingPort.Reagreement.EXPIRED);

        service("1.1").confirm(COOKIE, true, true, "1.1", "1.0");

        ArgumentCaptor<TermsConsent> consent = ArgumentCaptor.forClass(TermsConsent.class);
        verify(pendings).confirmReagreement(any(), any(), anyLong(), consent.capture(), any(), anyLong());
        assertThat(consent.getValue().privacyNoticeVersion()).isEqualTo("1.1");
    }
}
