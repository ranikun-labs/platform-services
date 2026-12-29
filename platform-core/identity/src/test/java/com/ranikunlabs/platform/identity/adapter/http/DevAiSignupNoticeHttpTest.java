package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.devai.GoogleSignupService;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Pending;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 가입 요청의 처리방침 버전이 컨트롤러를 거쳐 서버 판정까지 닿는지 확인한다(RPL-673). 서버 설정은 1.1이다.
 * 서비스 쪽은 실제 구현을 쓰고, 저장소와 메일만 가짜로 둔다.
 */
class DevAiSignupNoticeHttpTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");
    private static final String COOKIE = "pending-cookie";
    private static final String EMAIL_ID_BODY = "{\"loginId\":\"a.dev\",\"email\":\"a@example.com\",\"password\":\"correct-horse\"%s}";
    private static final String EMAIL_ONLY_BODY = "{\"email\":\"a@example.com\",\"password\":\"correct-horse\"%s}";

    private final List<NewPasswordAccount> attempts = new ArrayList<>();
    private final VerificationCodeSender mail = mock(VerificationCodeSender.class);
    private MockMvc signupMvc;
    private MockMvc googleMvc;
    private GoogleSignupPendingPort pendings;
    private GoogleAccountPort googleAccounts;

    @BeforeEach
    void setUp() {
        AccountRegistrationPort registration = account -> {
            attempts.add(account);
            return new AccountRegistrationPort.Registered(UUID.randomUUID());
        };
        // 설정: 1.0은 약관 기준 시점부터, 1.1은 예고 뒤 시행. 개인정보 고지 버전은 1.1이다.
        TermsCatalog terms = TermsCatalog.parse("1.0|2020-01-01|reagree;1.1|2020-02-01|notice", "1.1");
        var signup = new DevAiSignupService(registration, password -> "hashed", mail, terms, Clock.fixed(NOW, ZoneOffset.UTC),
                email -> true, new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
        signupMvc = MockMvcBuilders.standaloneSetup(new DevAiAuthController(signup, mock(DevAiEmailVerificationService.class),
                mock(DevAiSessionService.class), new DevAiOriginPolicy(List.of(ORIGIN)), new DevAiRefreshCookie("Lax"), true, true))
                .build();

        pendings = mock(GoogleSignupPendingPort.class);
        googleAccounts = mock(GoogleAccountPort.class);
        var google = new GoogleSignupService(pendings, googleAccounts, mock(com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort.class),
                terms, mock(com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort.class),
                mock(com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort.class),
                mock(com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory.class),
                mock(DevAiSessionService.class), mock(com.ranikunlabs.platform.identity.application.port.devai.DisconnectAccessPort.class),
                Clock.fixed(NOW, ZoneOffset.UTC));
        googleMvc = MockMvcBuilders.standaloneSetup(new DevAiGoogleSignupController(google, new DevAiOriginPolicy(List.of(ORIGIN)),
                new DevAiRefreshCookie("Lax"))).build();
        when(pendings.find(anyString(), anyLong())).thenReturn(Optional.of(new Pending(Kind.SIGNUP, "sub-1", "g@example.com", null,
                null, null, null, null, NOW.getEpochSecond(), NOW.getEpochSecond() + 600)));
        when(googleAccounts.confirmSignup(any(), any(), any(), any(), anyLong(), any()))
                .thenReturn(new GoogleAccountPort.PendingGone());
    }

    private org.springframework.test.web.servlet.ResultActions postSignup(String body) throws Exception {
        return signupMvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private org.springframework.test.web.servlet.ResultActions postGoogle(String body) throws Exception {
        return googleMvc.perform(post(DevAiGoogleSignupController.CONFIRM).contentType(MediaType.APPLICATION_JSON)
                .header("Origin", ORIGIN).cookie(new jakarta.servlet.http.Cookie(DevAiGoogleSignupController.COOKIE, COOKIE))
                .content(body));
    }

    @Test
    void anEmailIdSignupWithTheConfiguredVersionIsCreatedAndRecordsIt() throws Exception {
        postSignup(EMAIL_ID_BODY.formatted(",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\",\"privacyNoticeVersion\":\"1.1\""))
                .andExpect(status().isCreated());
        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0).consent().privacyNoticeVersion()).isEqualTo("1.1");
    }

    @Test
    void anEmailIdSignupWithoutTheFieldIsRefusedWhileTheSettingIsOneOne() throws Exception {
        postSignup(EMAIL_ID_BODY.formatted(",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\""))
                .andExpect(status().isConflict()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string(org.hamcrest.Matchers.containsString("TERMS_CHANGED")));
        assertThat(attempts).isEmpty();
        verify(mail, never()).notifyRegistrationNotCreated(any());
    }

    @Test
    void anEmailOnlySignupWithTheConfiguredVersionIsCreatedAndAMissingFieldIsRefused() throws Exception {
        postSignup(EMAIL_ONLY_BODY.formatted(",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\",\"privacyNoticeVersion\":\"1.1\""))
                .andExpect(status().isCreated());
        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0).consent().privacyNoticeVersion()).isEqualTo("1.1");

        postSignup(EMAIL_ONLY_BODY.formatted(",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\""))
                .andExpect(status().isConflict());
        assertThat(attempts).hasSize(1);
    }

    @Test
    void aGoogleSignupConfirmComparesTheValueSentWithTheServerSetting() throws Exception {
        postGoogle("{\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\",\"privacyNoticeVersion\":\"1.1\"}")
                .andExpect(status().isGone());
        verify(googleAccounts).confirmSignup(any(), any(), any(), any(), anyLong(), any());
    }

    @Test
    void aGoogleSignupConfirmWithoutTheFieldIsRefusedBeforeAnyAccountWork() throws Exception {
        postGoogle("{\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.1\"}")
                .andExpect(status().isConflict()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string(org.hamcrest.Matchers.containsString("TERMS_CHANGED")));
        verify(googleAccounts, never()).confirmSignup(any(), any(), any(), any(), anyLong(), any());
    }
}
