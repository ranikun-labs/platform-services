package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DevAiAuthControllerTest {

    private static final String ORIGIN = "https://fe.example.test";

    private DevAiSignupService signup;
    private DevAiEmailVerificationService verification;
    private DevAiSessionService session;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        signup = mock(DevAiSignupService.class);
        verification = mock(DevAiEmailVerificationService.class);
        session = mock(DevAiSessionService.class);
        mvc = MockMvcBuilders.standaloneSetup(new DevAiAuthController(
                signup, verification, session, new DevAiOriginPolicy(List.of(ORIGIN)), new DevAiRefreshCookie("Lax"))).build();
    }

    private static final String LOGIN_BODY = "{\"loginId\":\"alice.dev\",\"password\":\"correct-horse\"}";

    @Test
    void sessionEndpointsRejectMissingOrDifferentOriginBeforeAnyWork() throws Exception {
        for (String path : List.of(DevAiAuthController.LOGIN, DevAiAuthController.REFRESH, DevAiAuthController.LOGOUT)) {
            for (String bad : new String[] {null, "https://evil.example.test", "https://fe.example.test/", "HTTPS://FE.EXAMPLE.TEST", "null", "*"}) {
                var request = post(path).contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY)
                        .cookie(new Cookie(DevAiRefreshCookie.NAME, "x"));
                if (bad != null) {
                    request.header("Origin", bad);
                }
                mvc.perform(request).andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("CSRF_INVALID"));
            }
        }
        verifyNoInteractions(session);
    }

    @Test
    void loginSetsTheSecureHostOnlyCookieAndNoStore() throws Exception {
        when(session.login("alice.dev", "correct-horse", null)).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("access.jwt.value", Instant.parse("2030-01-01T00:30:00Z")), "raw-refresh", 2_592_000));
        MvcResult result = mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.accessToken").value("access.jwt.value"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andReturn();
        String cookie = result.getResponse().getHeader("Set-Cookie");
        assertThat(cookie).startsWith("__Secure-devai_refresh=raw-refresh")
                .contains("HttpOnly").contains("Secure").contains("Path=/api/v1/auth/dev-ai/session")
                .contains("Max-Age=2592000").contains("SameSite=Lax").doesNotContain("Domain");
    }

    /** 연결 요청에서 온 로그인만 interactionUid를 싣는다. 형식 오류는 계정을 보기 전에 400이고, 정상 값은 응답을 바꾸지 않는다. */
    @Test
    void loginAcceptsAnOptionalConnectionRequestAndRefusesMalformedOnesBeforeAnyAccountWork() throws Exception {
        when(session.login("alice.dev", "correct-horse", "uid-A")).thenReturn(new DevAiSessionService.LoginUnauthenticated());
        String withUid = LOGIN_BODY.substring(0, LOGIN_BODY.lastIndexOf('}')) + ",\"interactionUid\":";
        mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                        .content(withUid + "\"uid-A\"}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("UNAUTHENTICATED"));
        org.mockito.Mockito.clearInvocations(session);
        for (String bad : new String[] {"\"\"", "\"has space\"", "\"" + "x".repeat(129) + "\"", "null", "7", "\"uid-A\",\"extra\":\"x\""}) {
            mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                            .content(withUid + bad + "}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(session);
    }

    @Test
    void failuresMapToTheAgreedStatusAndCodes() throws Exception {
        when(session.login(any(), any(), any())).thenReturn(new DevAiSessionService.LoginUnauthenticated());
        login().andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("UNAUTHENTICATED"));
        when(session.login(any(), any(), any())).thenReturn(new DevAiSessionService.LoginNotGranted());
        login().andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("UNAUTHENTICATED"));
        when(session.login(any(), any(), any())).thenReturn(new DevAiSessionService.LoginUnavailable());
        login().andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("temporarily_unavailable"));
        when(session.refresh("c")).thenReturn(new DevAiSessionService.RefreshInvalidGrant());
        mvc.perform(post(DevAiAuthController.REFRESH).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                        .cookie(new Cookie(DevAiRefreshCookie.NAME, "c")))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("invalid_grant"));
    }

    private org.springframework.test.web.servlet.ResultActions login() throws Exception {
        return mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY));
    }

    @Test
    void logoutClearsTheCookieAndDoesNotClaimTheAccessTokenIsInvalid() throws Exception {
        when(session.logout("c")).thenReturn(DevAiSessionService.LogoutResult.CLOSED);
        MvcResult result = mvc.perform(post(DevAiAuthController.LOGOUT).header("Origin", ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON).cookie(new Cookie(DevAiRefreshCookie.NAME, "c")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("refresh_session_closed"))
                .andReturn();
        assertThat(result.getResponse().getHeader("Set-Cookie")).contains("Max-Age=0").contains("Path=/api/v1/auth/dev-ai/session");
        String body = result.getResponse().getContentAsString().toLowerCase();
        assertThat(body).contains("remain valid until they expire").doesNotContain("revoked").doesNotContain("invalidated");
    }

    @Test
    void logoutKeepsTheCookieWhenRevocationIsUnknown() throws Exception {
        when(session.logout("c")).thenReturn(DevAiSessionService.LogoutResult.UNAVAILABLE);
        MvcResult result = mvc.perform(post(DevAiAuthController.LOGOUT).header("Origin", ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON).cookie(new Cookie(DevAiRefreshCookie.NAME, "c")))
                .andExpect(status().isServiceUnavailable()).andReturn();
        assertThat(result.getResponse().getHeader("Set-Cookie")).isNull();
    }

    @Test
    void bodiesMustHaveExactlyTheExpectedStringFields() throws Exception {
        for (String body : new String[] {
                "{\"loginId\":\"a\"}", "{\"loginId\":\"alice.dev\",\"password\":\"p\",\"extra\":\"x\"}",
                "{\"loginId\":1,\"password\":\"p\"}", "[]", "{"}) {
            mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
        }
        mvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN).contentType(MediaType.TEXT_PLAIN).content(LOGIN_BODY))
                .andExpect(status().isUnsupportedMediaType());
        verify(session, org.mockito.Mockito.never()).login(any(), any(), any());
    }

    @Test
    void verificationRequestAlwaysLooksAcceptedAndSignupConflictLooksLikeANewSignup() throws Exception {
        when(verification.request("who.dev")).thenReturn(DevAiEmailVerificationService.RequestResult.ACCEPTED);
        mvc.perform(post(DevAiAuthController.VERIFY_REQUEST).contentType(MediaType.APPLICATION_JSON).content("{\"loginId\":\"who.dev\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("accepted"));
        when(signup.signup(any(), any(), any(), any())).thenReturn(new DevAiSignupService.Conflict());
        mvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"a.dev\",\"email\":\"a@example.com\",\"password\":\"correct-horse\"}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("verification_required"))
                .andExpect(jsonPath("$.error").doesNotExist());
        // 새 가입과 응답이 한 글자도 다르지 않다(상태 코드·본문 모두).
        when(signup.signup(any(), any(), any(), any())).thenReturn(new DevAiSignupService.Created(java.util.UUID.randomUUID()));
        var createdResponse = mvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"a.dev\",\"email\":\"a@example.com\",\"password\":\"correct-horse\"}"))
                .andReturn().getResponse();
        when(signup.signup(any(), any(), any(), any())).thenReturn(new DevAiSignupService.Conflict());
        var conflictResponse = mvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"a.dev\",\"email\":\"a@example.com\",\"password\":\"correct-horse\"}"))
                .andReturn().getResponse();
        org.assertj.core.api.Assertions.assertThat(conflictResponse.getStatus()).isEqualTo(createdResponse.getStatus());
        org.assertj.core.api.Assertions.assertThat(conflictResponse.getContentAsString()).isEqualTo(createdResponse.getContentAsString());
    }

    @Test
    void originPolicyRefusesWildcardsAndSloppyEntriesAtStartup() {
        for (String bad : new String[] {"*", "https://*.example.test", "https://fe.example.test/", "null", "http://fe.example.test",
                "https://FE.example.test", "https://fe.example.test/path"}) {
            assertThatThrownBy(() -> new DevAiOriginPolicy(List.of(bad))).as(bad).isInstanceOf(IllegalStateException.class);
        }
        assertThat(new DevAiOriginPolicy(List.of("http://localhost:5173")).permits("http://localhost:5173")).isTrue();
        assertThatThrownBy(() -> new DevAiOriginPolicy(List.of())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sameSiteNoneIsNeverTheImplicitValue() {
        assertThat(new DevAiRefreshCookie("Lax").issue("v", 10)).contains("SameSite=Lax");
        assertThatThrownBy(() -> new DevAiRefreshCookie("none-ish")).isInstanceOf(IllegalArgumentException.class);
    }

    /** 가입 스위치가 꺼지면 가입과 가입용 코드 발송만 막고, 로그인·인증 완료·갱신은 그대로 동작한다. */
    @Test
    void signupSwitchOffRefusesSignupAndCodeSendButKeepsLoginAndVerification() throws Exception {
        var closed = mock(DevAiSignupService.class);
        var closedVerification = mock(DevAiEmailVerificationService.class);
        var closedSession = mock(DevAiSessionService.class);
        var closedMvc = MockMvcBuilders.standaloneSetup(new DevAiAuthController(
                closed, closedVerification, closedSession, new DevAiOriginPolicy(List.of(ORIGIN)),
                new DevAiRefreshCookie("Lax"), false)).build();

        // 가입 요청: 서비스를 부르지 않고, 계정 유무와 무관한 같은 오류 응답을 낸다.
        closedMvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"a.dev\",\"email\":\"a@example.com\",\"password\":\"correct-horse\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("temporarily_unavailable"))
                .andExpect(jsonPath("$.status").doesNotExist());
        verifyNoInteractions(closed);

        // 가입용 이메일 코드 발송도 같은 방식으로 막고, 발송 서비스를 부르지 않는다.
        closedMvc.perform(post(DevAiAuthController.VERIFY_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"who.dev\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("temporarily_unavailable"));
        verifyNoInteractions(closedVerification);

        // 인증 완료는 막지 않는다(기존 계정의 확인 절차).
        when(closedVerification.confirm("who.dev", "123456")).thenReturn(DevAiEmailVerificationService.ConfirmOutcome.CONFIRMED);
        closedMvc.perform(post(DevAiAuthController.VERIFY_CONFIRM).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginId\":\"who.dev\",\"code\":\"123456\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("verified"));

        // 로그인은 정상이다(접근 판정은 서비스가 그대로 한다).
        when(closedSession.login("alice.dev", "correct-horse", null)).thenReturn(new DevAiSessionService.LoginSuccess(
                new IssuedDevAiAccessToken("access.jwt.value", Instant.parse("2030-01-01T00:30:00Z")), "raw-refresh", 2_592_000));
        closedMvc.perform(post(DevAiAuthController.LOGIN).header("Origin", ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON).content(LOGIN_BODY))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").value("access.jwt.value"));
    }
}
