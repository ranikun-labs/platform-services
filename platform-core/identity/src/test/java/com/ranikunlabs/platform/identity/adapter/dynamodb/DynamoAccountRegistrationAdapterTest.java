package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.DuplicateEmail;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.DuplicateLoginId;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.Registered;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort.NewCommonAccount;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoAccountRegistrationAdapterTest {

    private static final long NOW = 1_800_000_000L;
    private final UUID accountId = UUID.randomUUID();
    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final DynamoAccountRegistrationAdapter adapter = new DynamoAccountRegistrationAdapter(
            dynamo, "identity", "acct-status", clock, Duration.ofHours(24), 0);

    private static NewPasswordAccount account(UUID id, String email, String loginId) {
        return new NewPasswordAccount(id, email, loginId, "$2a$10$hash",
                new com.ranikunlabs.platform.identity.application.port.devai.TermsConsent(
                        Product.DEV_HARNESS, "1.0", "1.0", "email", true, null, 1L));
    }

    private static TransactionCanceledException canceledAt(int index, int size) {
        var reasons = new java.util.ArrayList<CancellationReason>();
        for (int i = 0; i < size; i++) {
            reasons.add(CancellationReason.builder()
                    .code(i == index ? "ConditionalCheckFailed" : "None").build());
        }
        return (TransactionCanceledException) TransactionCanceledException.builder()
                .message("canceled").cancellationReasons(reasons).build();
    }

    @Test
    void successWritesSixItemsInFixedOrderWithNormalizedEmailKey() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        var result = adapter.register(account(accountId, "  Alice@Example.COM ", "alice"));

        assertThat(result).isEqualTo(new Registered(accountId));
        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        var items = captor.getValue().transactItems();
        assertThat(items).hasSize(7);

        var email = items.get(0).put();
        assertThat(email.tableName()).isEqualTo("identity");
        assertThat(email.item().get("pk").s()).isEqualTo("EMAIL#alice@example.com");
        assertThat(email.item().get("pendingExpiresAt").n()).isEqualTo(Long.toString(NOW + 86_400));
        assertThat(email.conditionExpression())
                .isEqualTo("attribute_not_exists(#pk) OR (attribute_not_exists(#va) AND attribute_not_exists(#lu) AND #pe < :now)");

        assertThat(items.get(1).put().item().get("pk").s()).isEqualTo("LOGIN#alice");
        assertThat(items.get(2).put().item().get("sk").s()).isEqualTo("PROFILE");
        assertThat(items.get(3).put().item().get("sk").s()).isEqualTo("CRED#PASSWORD");
        assertThat(items.get(3).put().item().get("passwordHash").s()).isEqualTo("$2a$10$hash");

        var status = items.get(4).put();
        assertThat(status.tableName()).isEqualTo("acct-status");
        assertThat(status.item().get("accountStatus").s()).isEqualTo("INACTIVE");
        assertThat(status.item().get("version").n()).isEqualTo("1");
        assertThat(status.item()).doesNotContainKey("devAiAccess").doesNotContainKey("ttl");

        assertThat(items.get(5).put().item().get("sk").s()).startsWith("AUDIT#");
        var consent = items.get(6).put().item();
        assertThat(consent.get("sk").s()).isEqualTo("CONSENT_TERMS#1.0");
        assertThat(consent).containsOnlyKeys("pk", "sk", "agreedAt", "ageConfirmedAt", "privacyNoticeVersion", "channel");
    }

    /** 공통 계정의 쓰기는 동의 기록만 빠지고 나머지와 중복 판정이 같다(부록 R.5). */
    @Test
    void commonAccountWritesTheSameItemsWithoutAnyConsent() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenReturn(TransactWriteItemsResponse.builder().build());
        var common = new NewCommonAccount(accountId, "alice@example.com", "alice", "$2a$10$hash");

        assertThat(adapter.registerCommon(common)).isEqualTo(new Registered(accountId));
        adapter.register(account(accountId, "alice@example.com", "alice"));

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo, times(2)).transactWriteItems(captor.capture());
        var commonItems = captor.getAllValues().get(0).transactItems();
        var devAiItems = captor.getAllValues().get(1).transactItems();
        assertThat(commonItems).hasSize(6);
        assertThat(commonItems.subList(0, 5)).isEqualTo(devAiItems.subList(0, 5));
        assertThat(commonItems.get(5).put().item().get("action").s()).isEqualTo("REGISTER");
        assertThat(commonItems.toString()).doesNotContain("CONSENT_TERMS#", "devAiAccess");
    }

    @Test
    void commonAccountReportsDuplicatesLikeTheDevAiSignup() {
        var common = new NewCommonAccount(accountId, "a@b.c", "x", "$2a$10$hash");
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceledAt(0, 6)).thenThrow(canceledAt(1, 6)).thenThrow(canceledAt(3, 6));

        assertThat(adapter.registerCommon(common)).isInstanceOf(DuplicateEmail.class);
        assertThat(adapter.registerCommon(common)).isInstanceOf(DuplicateLoginId.class);
        assertThatThrownBy(() -> adapter.registerCommon(common)).isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void emailConflictIsDuplicateEmailNotServerError() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceledAt(0, 7));

        assertThat(adapter.register(account(accountId, "a@b.c", "x"))).isInstanceOf(DuplicateEmail.class);
    }

    @Test
    void loginIdConflictIsDuplicateLoginId() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceledAt(1, 7));

        assertThat(adapter.register(account(accountId, "a@b.c", "x"))).isInstanceOf(DuplicateLoginId.class);
    }

    @Test
    void randomKeyCollisionFailsClosedAsStorageFailure() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceledAt(3, 7));

        assertThatThrownBy(() -> adapter.register(account(accountId, "a@b.c", "x")))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void conflictRetriesWithTheSameTokenAndThenFailsClosed() {
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(TransactionConflictException.builder().message("busy").build());

        assertThatThrownBy(() -> adapter.register(account(accountId, "a@b.c", "x")))
                .isInstanceOf(AccountStatusStoreException.class);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo, times(3)).transactWriteItems(captor.capture());
        var tokens = captor.getAllValues().stream().map(TransactWriteItemsRequest::clientRequestToken).distinct().toList();
        assertThat(tokens).hasSize(1);
        assertThat(tokens.get(0)).isNotBlank();
    }

    @Test
    void pendingWindowMustBeAtLeastOneSecond() {
        assertThatThrownBy(() -> new DynamoAccountRegistrationAdapter(
                dynamo, "identity", "acct-status", clock, Duration.ofMillis(10), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emailLockKeyUsesTheSharedNormalizationRule() {
        // DevAiEmail 단일 규칙과 같은 결과여야 한다(RPL-562). JPA 가입 판정도 같은 입력 규칙을 쓴다.
        assertThat(DynamoAccountRegistrationAdapter.normalizeEmail("  José@Example.COM "))
                .isEqualTo("josé@example.com");
        assertThat(DynamoAccountRegistrationAdapter.normalizeEmail(
                java.text.Normalizer.normalize("José@Example.com", java.text.Normalizer.Form.NFD)))
                .isEqualTo(DynamoAccountRegistrationAdapter.normalizeEmail("josé@example.com"));
    }

    @Test
    void compatibilityCharacterEmailIsRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> adapter.register(account(accountId, "ｕｓｅｒ@example.com", "x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamoAccountRegistrationAdapter.normalizeEmail("ｕｓｅｒ@example.com"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blankRegistrationFieldsAreRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> account(accountId, " ", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> account(accountId, "a@b.c", "")).isInstanceOf(IllegalArgumentException.class);
    }
}
