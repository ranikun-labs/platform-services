package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginInvalidInput;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginResult;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginUnavailable;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 로그인 입력 분기(RPL-673). '@'가 있으면 이메일, 없으면 아이디이고, 기능이 꺼지면 이메일은 지금과 같이 400이다. */
class DevAiEmailLoginDispatchTest {

    /** 호출 기록만 남기는 자격 확인 대역. 아이디와 이메일 경로가 어느 쪽으로 갔는지 본다. */
    private static final class RecordingCredentials implements CredentialPort {
        final List<String> calls = new ArrayList<>();
        boolean storeDown;

        @Override
        public AuthenticatedIdentity authenticate(String loginId, String password) throws InvalidCredentialsException {
            return verify(loginId, password);
        }

        @Override
        public AuthenticatedIdentity verify(String loginId, String password) throws InvalidCredentialsException {
            calls.add("id:" + loginId);
            if (storeDown) {
                throw new AccountStatusStoreException("down", null);
            }
            throw new InvalidCredentialsException();
        }

        @Override
        public AuthenticatedIdentity verifyEmail(String normalizedEmail, String password) throws InvalidCredentialsException {
            calls.add("email:" + normalizedEmail);
            throw new AccountStatusStoreException("down", null);
        }
    }

    private static DevAiSessionService session(RecordingCredentials credentials, boolean emailLogin) {
        // 이 시험의 경로(입력 분기, 저장소 장애)는 아래 의존성을 쓰지 않는다. 실제로 쓰이면 시험이 깨지도록 빈 대역을 둔다.
        return new DevAiSessionService(credentials,
                new DevAiEntitlementService(unusedStore()),
                (com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort) unusedProxy(
                        com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.class),
                (com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort) unusedProxy(
                        com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort.class),
                (com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory) unusedProxy(
                        com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory.class),
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), java.time.ZoneOffset.UTC),
                new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()),
                emailLogin);
    }

    private static Object unusedProxy(Class<?> type) {
        return Proxy.newProxyInstance(DevAiEmailLoginDispatchTest.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    throw new AssertionError("unexpected dependency call: " + method.getName());
                });
    }

    private static com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort unusedStore() {
        return (com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort) unusedProxy(
                com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.class);
    }

    /** 기능이 꺼져 있으면 '@' 입력은 자격 확인 전에 400으로 끝난다(지금과 같다). */
    @Test
    void emailInputIsInvalidInputWhileTheFeatureIsOff() {
        RecordingCredentials credentials = new RecordingCredentials();
        LoginResult result = session(credentials, false).login("Alice@Example.com", "correct-horse-1");
        assertThat(result).isInstanceOf(LoginInvalidInput.class);
        assertThat(credentials.calls).isEmpty();
    }

    /** 형식이 틀린 이메일은 기능이 켜져 있어도 400이다(계정 여부를 드러내지 않는다). */
    @Test
    void malformedEmailIsInvalidInputEvenWhenTheFeatureIsOn() {
        RecordingCredentials credentials = new RecordingCredentials();
        assertThat(session(credentials, true).login("not@", "correct-horse-1")).isInstanceOf(LoginInvalidInput.class);
        assertThat(session(credentials, true).login("@example.com", "correct-horse-1")).isInstanceOf(LoginInvalidInput.class);
        assertThat(credentials.calls).isEmpty();
    }

    /** 켜져 있으면 이메일은 정규화(DevAiEmail)한 값으로 이메일 경로에만 간다. 아이디 경로는 호출되지 않는다. */
    @Test
    void emailGoesOnlyToTheEmailPathWithTheSharedNormalization() {
        RecordingCredentials credentials = new RecordingCredentials();
        credentials.storeDown = true;
        LoginResult result = session(credentials, true).login("  Alice@Example.COM ", "correct-horse-1");
        assertThat(result).isInstanceOf(LoginUnavailable.class);
        assertThat(credentials.calls).containsExactly("email:alice@example.com");
    }

    /** 아이디 입력은 '@'가 없으므로 기능 스위치와 상관없이 지금과 같은 아이디 경로다. */
    @Test
    void loginIdStillGoesToTheIdPathWhateverTheFeatureSwitch() {
        for (boolean on : new boolean[] {false, true}) {
            RecordingCredentials credentials = new RecordingCredentials();
            credentials.storeDown = true;
            session(credentials, on).login("alice", "correct-horse-1");
            assertThat(credentials.calls).containsExactly("id:alice");
        }
    }
}
