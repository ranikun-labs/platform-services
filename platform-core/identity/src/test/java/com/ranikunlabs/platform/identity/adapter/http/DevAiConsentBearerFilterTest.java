package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** O3: 서명 키를 못 읽으면 401이 아니라 503이다. 토큰 자체의 결함은 401이다. */
class DevAiConsentBearerFilterTest {

    @Test
    void keyLoadFailureIs503AndATokenDefectIs401() throws Exception {
        AccountStatusMirrorPort mirror = mock(AccountStatusMirrorPort.class);
        RevokePendingPort revoke = mock(RevokePendingPort.class);

        DevAiAccessTokenVerifier brokenKey = new DevAiAccessTokenVerifier(
                () -> {
                    throw new IllegalStateException("secret could not be loaded");
                }, "iss", "aud", Clock.systemUTC());
        MockHttpServletResponse unavailable = run(new DevAiConsentBearerFilter(brokenKey, mirror, revoke), "Bearer some.jwt.value");
        assertThat(unavailable.getStatus()).isEqualTo(503);

        DevAiAccessTokenVerifier goodKey = new DevAiAccessTokenVerifier(() -> new byte[48], "iss", "aud", Clock.systemUTC());
        MockHttpServletResponse defective = run(new DevAiConsentBearerFilter(goodKey, mirror, revoke), "Bearer some.jwt.value");
        assertThat(defective.getStatus()).isEqualTo(401);
        verifyNoInteractions(mirror, revoke);
    }

    private static MockHttpServletResponse run(DevAiConsentBearerFilter filter, String authorization) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/dev-ai/consent/token");
        request.addHeader("Authorization", authorization);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
