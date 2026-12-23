package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.http.DevAiSignupHttp;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;

/** 이메일 가입의 연령 확인과 약관 동의(부록 O.8). 실제 컨트롤러·서비스·어댑터를 쓰고 저장소만 메모리다. */
class DevAiSignupConsentTest {

    private final Env env = new Env();

    private static String body(String loginId, String email, String consent) {
        return "{\"loginId\":\"" + loginId + "\",\"email\":\"" + email + "\",\"password\":\"correct-horse\"" + consent + "}";
    }

    private static final String AGREED = ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"1.0\"";

    private static MockMvc mvc(DevAiAuthServices services) {
        return DevAiSignupHttp.mvc(services);
    }

    @Test
    void theConsentRecordIsWrittenWithTheAccount() {
        env.with(services -> {
            var response = DevAiSignupHttp.signup(mvc(services), body("ann.dev", "ann@example.com", AGREED));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(response.getContentAsString()).isEqualTo("{\"status\":\"verification_required\"}");
            UUID account = env.accountOf("ann.dev");
            var row = env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CONSENT_TERMS#1.0")));
            String now = Long.toString(env.clock.instant().getEpochSecond());
            assertThat(row).containsOnlyKeys("pk", "sk", "agreedAt", "ageConfirmedAt", "privacyNoticeVersion", "channel");
            assertThat(row.get("agreedAt").n()).isEqualTo(now);
            assertThat(row.get("ageConfirmedAt").n()).isEqualTo(now);
            assertThat(row.get("privacyNoticeVersion").s()).isEqualTo("1.0");
            assertThat(row.get("channel").s()).isEqualTo("email");
        });
    }

    /** 확인이 없거나 틀리면 아무것도 만들지 않고, 응답은 그 이메일·아이디의 계정이 있는지와 무관하다. */
    @Test
    void missingOrInvalidConsentCreatesNothingAndDoesNotDependOnExistingAccounts() {
        env.with(services -> {
            env.signupAndVerify(services, "owner.dev", "owner@example.com");
            int identityRows = env.db.itemCount(IDENTITY);
            Map<String, List<String>> cases = Map.of(
                    "400 {\"error\":\"SIGNUP_CONSENT_REQUIRED\"}", List.of("",
                            ",\"termsAgreed\":true,\"termsVersion\":\"1.0\"", ",\"ageConfirmed\":true,\"termsVersion\":\"1.0\"",
                            ",\"ageConfirmed\":false,\"termsAgreed\":true,\"termsVersion\":\"1.0\"",
                            ",\"ageConfirmed\":true,\"termsAgreed\":false,\"termsVersion\":\"1.0\""),
                    "400 {\"error\":\"INVALID_REQUEST\"}", List.of(
                            ",\"ageConfirmed\":\"true\",\"termsAgreed\":true,\"termsVersion\":\"1.0\"",
                            ",\"ageConfirmed\":true,\"termsAgreed\":1,\"termsVersion\":\"1.0\"",
                            ",\"ageConfirmed\":null,\"termsAgreed\":true,\"termsVersion\":\"1.0\"",
                            ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":1.0", AGREED + ",\"extra\":true"),
                    "409 {\"error\":\"TERMS_CHANGED\"}", List.of(
                            ",\"ageConfirmed\":true,\"termsAgreed\":true,\"termsVersion\":\"0.9\"",
                            ",\"ageConfirmed\":true,\"termsAgreed\":true"));
            cases.forEach((expected, consents) -> consents.forEach(consent -> {
                for (String[] who : new String[][] {{"new.dev", "new@example.com"}, {"owner.dev", "owner@example.com"}}) {
                    var response = DevAiSignupHttp.signup(mvc(services), body(who[0], who[1], consent));
                    assertThat(response.getStatus() + " " + DevAiSignupHttp.text(response)).as(consent + who[0]).isEqualTo(expected);
                    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
                }
            }));
            assertThat(env.db.itemCount(IDENTITY)).isEqualTo(identityRows);
            assertThat(env.db.itemCount(STATUS)).isEqualTo(1);
        });
    }

    @Test
    void whenTheRegistrationTransactionFailsNeitherTheAccountNorTheConsentRemains() {
        env.with(services -> {
            env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT, InMemoryDynamoDb.sdkFailure("down"), null));
            assertThat(DevAiSignupHttp.signup(mvc(services), body("ann.dev", "ann@example.com", AGREED)).getStatus()).isEqualTo(503);
            assertThat(env.db.itemCount(IDENTITY)).isZero();
            assertThat(env.db.itemCount(STATUS)).isZero();
        });
    }

    /** 새 약관이 시행되면 재기동 없이 옛 버전의 동의를 받지 않는다. */
    @Test
    void aNewVersionTakesEffectOnItsDate() {
        env.runner("platform.identity.dev-ai-auth.terms=1.0|2020-01-01|reagree;1.1|2099-01-01|notice").run(context -> {
            DevAiAuthServices services = DevMailboxes.services(context);
            assertThat(DevAiSignupHttp.signup(mvc(services), body("ann.dev", "ann@example.com", AGREED)).getStatus()).isEqualTo(201);
            env.clock.now = java.time.Instant.parse("2099-01-01T00:00:00+09:00");
            assertThat(DevAiSignupHttp.text(DevAiSignupHttp.signup(mvc(services), body("bob.dev", "bob@example.com", AGREED))))
                    .isEqualTo("{\"error\":\"TERMS_CHANGED\"}");
            assertThat(DevAiSignupHttp.signup(mvc(services), body("bob.dev", "bob@example.com", AGREED.replace("1.0", "1.1"))).getStatus())
                    .isEqualTo(201);
        });
    }

    /** 약관 설정이 없으면 가입만 닫히고 로그인은 그대로다. */
    @Test
    void withoutConfiguredTermsSignupIsClosedButTheServerStarts() {
        env.runner("platform.identity.dev-ai-auth.terms=", "platform.identity.dev-ai-auth.privacy-notice-version=").run(context -> {
            assertThat(context).hasNotFailed();
            DevAiAuthServices services = DevMailboxes.services(context);
            var response = DevAiSignupHttp.signup(mvc(services), body("ann.dev", "ann@example.com", AGREED));
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(DevAiSignupHttp.text(response)).isEqualTo("{\"error\":\"temporarily_unavailable\"}");
            assertThat(env.db.itemCount(IDENTITY)).isZero();
        });
        env.runner("platform.identity.dev-ai-auth.terms=1.0|not-a-date|reagree").run(context -> assertThat(context).hasFailed());
    }
}
