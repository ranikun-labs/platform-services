package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Google 가입 스위치(signup-enabled=false) 시험. Dynamo 호출은 가짜다. 새 계정을 만드는 쓰기(Transact)가 나가지 않는지,
 * 기존 연결 계정 로그인과 이메일 중복 판정은 그대로인지 확인한다.
 */
class DynamoGoogleAccountSignupSwitchTest {

    private static final String SUB = "google-sub-1";
    private static final String EMAIL = "person@gmail.com";
    private static final UUID EXISTING = UUID.fromString("3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b");
    private static final UUID CANDIDATE = UUID.fromString("7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d");

    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final EmailIndexKeyer keyer = mock(EmailIndexKeyer.class);

    private DynamoGoogleAccountAdapter adapter(boolean signupEnabled) {
        when(keyer.indexKey(EMAIL)).thenReturn("kid1#hex");
        return new DynamoGoogleAccountAdapter(dynamo, "dev-identity", "dev-account-status",
                Clock.systemUTC(), keyer, 0, signupEnabled);
    }

    /** GetItem 응답을 호출 순서대로 준다. 빈 Map이면 항목 없음이다. */
    private void answer(Map<String, AttributeValue>... items) {
        GetItemResponse[] responses = new GetItemResponse[items.length];
        for (int i = 0; i < items.length; i++) {
            responses[i] = GetItemResponse.builder().item(items[i]).build();
        }
        var first = responses[0];
        var rest = java.util.Arrays.copyOfRange(responses, 1, responses.length);
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(first, rest);
    }

    private static Map<String, AttributeValue> s(String key, String value) {
        return Map.of(key, AttributeValue.builder().s(value).build());
    }

    private void verifyNoWrite() {
        verify(dynamo, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void switchOffRefusesANewGoogleAccountWithoutWriting() {
        answer(Map.of(), Map.of());
        var resolution = adapter(false).resolve(SUB, EMAIL, true);
        assertThat(resolution).isInstanceOf(GoogleAccountPort.SignupClosed.class);
        verifyNoWrite();
    }

    @Test
    void switchOffRefusesTakingOverAPendingEmailLockWithoutWriting() {
        // 인증 전(pending) 잠금이 있으면 인수 경로다. 스위치가 꺼졌으면 인수도 새 계정 생성이므로 막는다.
        answer(Map.of(), s("accountId", EXISTING.toString()));
        var resolution = adapter(false).resolve(SUB, EMAIL, true);
        assertThat(resolution).isInstanceOf(GoogleAccountPort.SignupClosed.class);
        verifyNoWrite();
    }

    @Test
    void switchOffAlsoRefusesTheConfirmationOfASignupThatHadStarted() {
        var consent = new com.ranikunlabs.platform.identity.application.port.devai.TermsConsent(com.ranikunlabs.platform.identity.core.Product.DEV_HARNESS, "1.0", "1.0", "google", true, null, 1_000L);
        assertThat(adapter(false).confirmSignup("hash", SUB, EMAIL, CANDIDATE, 1_000L, consent))
                .isInstanceOf(GoogleAccountPort.SignupClosed.class);
        verifyNoWrite();
    }

    @Test
    void switchOffKeepsExistingLinkedGoogleLoginWorking() {
        answer(s("accountId", EXISTING.toString()));
        var resolution = adapter(false).resolve(SUB, EMAIL, true);
        assertThat(resolution).isEqualTo(new GoogleAccountPort.Linked(EXISTING));
        verifyNoWrite();
    }

    @Test
    void switchOffKeepsEmailInUseForAVerifiedLock() {
        answer(Map.of(), Map.of("accountId", AttributeValue.builder().s(EXISTING.toString()).build(),
                "verifiedAt", AttributeValue.builder().n("1").build()), Map.of());
        var resolution = adapter(false).resolve(SUB, EMAIL, true);
        assertThat(resolution).isInstanceOf(GoogleAccountPort.EmailInUse.class);
        verifyNoWrite();
    }

    @Test
    void switchOffLeavesANonAuthoritativeEmailUntouched() {
        answer(Map.of());
        var resolution = adapter(false).resolve(SUB, EMAIL, false);
        assertThat(resolution).isInstanceOf(GoogleAccountPort.NotAuthoritative.class);
        verifyNoWrite();
    }
}
