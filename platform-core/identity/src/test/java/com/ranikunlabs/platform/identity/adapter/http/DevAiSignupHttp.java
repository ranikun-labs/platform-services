package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 시험 전용. 실제 가입 컨트롤러를 조립한다. */
public final class DevAiSignupHttp {

    private DevAiSignupHttp() {
    }

    public static MockMvc mvc(DevAiAuthServices services) {
        return MockMvcBuilders.standaloneSetup(new DevAiAuthController(services.signup(), services.verification(), services.session(),
                new DevAiOriginPolicy(List.of("https://fe.example.test")), new DevAiRefreshCookie("Lax"))).build();
    }

    public static MockHttpServletResponse signup(MockMvc mvc, String json) {
        try {
            return mvc.perform(post(DevAiAuthController.SIGNUP).contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse();
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    public static String text(MockHttpServletResponse response) {
        try {
            return response.getContentAsString();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
