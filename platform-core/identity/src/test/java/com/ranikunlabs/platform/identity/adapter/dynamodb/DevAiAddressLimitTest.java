package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.http.DevAiAuthController;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 주소별 제한을 기본값으로 켠 실제 체인에서 주소별 한도와 계정·메일 주소별 한도가 함께 지켜지는지 본다. */
class DevAiAddressLimitTest {

    private static final String ORIGIN = "https://fe.example.test";
    private static final String ADDRESS = "203.0.113.7";
    private static final String OTHER_ADDRESS = "198.51.100.9";
    private static final String PASSWORD = "correct-horse";

    private final Env env = new Env();

    private interface Body {
        void run(DevAiAuthServices services, MockMvc mvc) throws Exception;
    }

    private void with(Body body, String... extra) {
        // 10분 창의 시작에 맞춰 시험 도중 창이 바뀌지 않게 한다.
        env.clock.now = Instant.ofEpochSecond(Math.floorDiv(Instant.now().getEpochSecond(), 600L) * 600L);
        new WebApplicationContextRunner()
                .withUserConfiguration(DevAiLoginFailureUniformityTest.Wiring.class)
                .withBean(DynamoDbClient.class, () -> env.db)
                .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                .withBean(Clock.class, () -> env.clock)
                .withBean(ResponseTimeFloor.Timing.class, () -> env.timing)
                .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> env.fetcher)
                .withPropertyValues(DevAiAuthFlowTest.BASE)
                .withPropertyValues(extra)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    body.run(DevMailboxes.services(context), MockMvcBuilders
                            .webAppContextSetup((WebApplicationContext) context.getSourceApplicationContext())
                            .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build());
                });
    }

    private static MockHttpServletResponse send(MockMvc mvc, String path, String address, String json) throws Exception {
        return mvc.perform(post(path).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(json)
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                })).andReturn().getResponse();
    }

    private static String signup(int n) {
        return "{\"loginId\":\"user" + n + ".dev\",\"email\":\"user" + n + "@example.com\",\"password\":\"" + PASSWORD
                + "\",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"}";
    }

    private static String codeRequest(int n) {
        return "{\"loginId\":\"user" + n + ".dev\"}";
    }

    private static void assertLimited(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getContentAsString()).isEqualTo("{\"error\":\"RATE_LIMITED\"}");
        assertThat(Long.parseLong(response.getHeader("Retry-After"))).isBetween(1L, 600L);
        assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo(ORIGIN);
        assertThat(response.getHeader("Access-Control-Expose-Headers")).isEqualTo("Retry-After");
    }

    @Test
    void oneAddressCanSignUpThirtyTimesInTenMinutes() {
        with((services, mvc) -> {
            for (int i = 1; i <= 30; i++) {
                assertThat(send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(i)).getStatus()).as("signup " + i).isEqualTo(201);
            }
            assertLimited(send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(31)));
            assertThat(send(mvc, DevAiAuthController.SIGNUP, OTHER_ADDRESS, signup(31)).getStatus()).isEqualTo(201);

            env.clock.now = env.clock.now.plusSeconds(600);
            assertThat(send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(32)).getStatus()).isEqualTo(201);
        });
    }

    @Test
    void thirtyPeopleOnOneAddressEachGetTheirCode() {
        with((services, mvc) -> {
            for (int i = 1; i <= 30; i++) {
                assertThat(send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(i)).getStatus()).as("signup " + i).isEqualTo(201);
            }
            var mailbox = DevMailboxes.of(services);
            for (int i = 1; i <= 30; i++) {
                assertThat(send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, codeRequest(i)).getStatus()).as("request " + i).isEqualTo(202);
                assertThat(mailbox.sentCount("user" + i + "@example.com")).as("mail " + i).isEqualTo(1);
            }
        });
    }

    @Test
    void codeRequestsWorkAgainInTheNextTenMinutes() {
        with((services, mvc) -> {
            send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(1));
            for (int i = 1; i <= 30; i++) {
                assertThat(send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, codeRequest(2)).getStatus()).as("request " + i).isEqualTo(202);
            }
            env.clock.now = env.clock.now.plusSeconds(599);
            var limited = send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, codeRequest(1));
            assertLimited(limited);
            assertThat(limited.getHeader("Retry-After")).isEqualTo("1");
            assertThat(DevMailboxes.of(services).sentCount("user1@example.com")).isZero();

            // 안내한 시간이 지나면 같은 주소에서 바로 된다.
            env.clock.now = env.clock.now.plusSeconds(1);
            assertThat(send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, codeRequest(1)).getStatus()).isEqualTo(202);
            assertThat(DevMailboxes.of(services).sentCount("user1@example.com")).isEqualTo(1);
        });
    }

    @Test
    void theSignupAndCodeRequestLimitsStayConfigurable() {
        with((services, mvc) -> {
            for (String path : new String[] {DevAiAuthController.SIGNUP, DevAiAuthController.VERIFY_REQUEST}) {
                for (int i = 0; i < 2; i++) {
                    assertThat(send(mvc, path, ADDRESS, "{}").getStatus()).as(path).isNotEqualTo(429);
                }
                assertLimited(send(mvc, path, ADDRESS, "{}"));
            }
        }, "platform.identity.dev-ai-auth.ip-rate-limit.signup.limit=2",
                "platform.identity.dev-ai-auth.ip-rate-limit.verify-request.limit=2");
    }

    @Test
    void oneEmailStillGetsTenCodesADayWithinTheAddressLimit() {
        with((services, mvc) -> {
            send(mvc, DevAiAuthController.SIGNUP, ADDRESS, signup(1));
            var mailbox = DevMailboxes.of(services);
            for (int i = 1; i <= 30; i++) {
                env.clock.now = env.clock.now.plusSeconds(2);
                assertThat(send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, "{\"loginId\":\"user1.dev\"}").getStatus())
                        .as("request " + i).isEqualTo(202);
                assertThat(mailbox.sentCount("user1@example.com")).isEqualTo(Math.min(i, 10));
            }
            assertLimited(send(mvc, DevAiAuthController.VERIFY_REQUEST, ADDRESS, "{\"loginId\":\"user1.dev\"}"));
            // 주소를 바꿔도 같은 메일 주소로는 더 보내지 않는다.
            env.clock.now = env.clock.now.plusSeconds(2);
            assertThat(send(mvc, DevAiAuthController.VERIFY_REQUEST, OTHER_ADDRESS, "{\"loginId\":\"user1.dev\"}").getStatus()).isEqualTo(202);
            assertThat(mailbox.sentCount("user1@example.com")).isEqualTo(10);
        });
    }

    @Test
    void tenWrongPasswordsStillLockTheAccountFromEveryAddress() {
        with((services, mvc) -> {
            env.signupAndVerify(services, "lock.dev", "lock@example.com");
            String right = "{\"loginId\":\"lock.dev\",\"password\":\"" + PASSWORD + "\"}";
            assertThat(send(mvc, DevAiAuthController.LOGIN, ADDRESS, right).getStatus()).isEqualTo(200);
            for (int i = 0; i < 10; i++) {
                assertThat(send(mvc, DevAiAuthController.LOGIN, ADDRESS, right.replace(PASSWORD, "wrong-password")).getStatus()).isEqualTo(401);
            }
            assertThat(send(mvc, DevAiAuthController.LOGIN, ADDRESS, right).getStatus()).isEqualTo(401);
            assertThat(send(mvc, DevAiAuthController.LOGIN, OTHER_ADDRESS, right).getStatus()).isEqualTo(401);
        });
    }
}
