package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DynamoCredentialAdapterTest {

    private final UUID account = UUID.randomUUID();
    private final String password = "correct-horse-1";
    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    /** 실제 cost와 무관하게 시험을 빠르게 하려고 4를 쓴다. 어댑터는 주입된 encoder를 그대로 쓴다. */
    private final PasswordEncoder encoder = spy(new BCryptPasswordEncoder(4));
    private final Map<String, Map<String, AttributeValue>> table = new HashMap<>();
    private final DynamoCredentialAdapter adapter = new DynamoCredentialAdapter(dynamo, "identity", encoder,
            java.time.Clock.systemUTC(), 10, 900, new com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider() {
                @Override
                public String keyId() {
                    return "k1";
                }

                @Override
                public byte[] hmacKey() {
                    return new byte[32];
                }
            });

    DynamoCredentialAdapterTest() {
        when(dynamo.getItem(any(GetItemRequest.class))).thenAnswer(invocation -> {
            GetItemRequest request = invocation.getArgument(0);
            String key = request.key().get("pk").s() + "|" + request.key().get("sk").s();
            return GetItemResponse.builder().item(table.getOrDefault(key, Map.of())).build();
        });
        table.put("LOGIN#alice|OWNER", Map.of("accountId", s(account.toString())));
        table.put("ACCT#" + account + "|CRED#PASSWORD", Map.of(
                "loginId", s("alice"),
                "passwordHash", s(encoder.encode(password))));
        clearInvocations(encoder, dynamo);
    }

    @Test
    void validLoginReturnsAccountAndUsesThreeConsistentReadsAndOneMatch() {
        AuthenticatedIdentity identity = adapter.authenticate("alice", password);

        assertThat(identity).isEqualTo(new AuthenticatedIdentity(account, "alice", 0L));
        verify(encoder, times(1)).matches(any(), any());
        verify(dynamo, times(3)).getItem(any(GetItemRequest.class));
    }

    @Test
    void everyFailureBranchCostsTheSameNumberOfReadsAndMatches() {
        table.put("LOGIN#mismatch|OWNER", Map.of("accountId", s(account.toString())));
        table.put("LOGIN#nocred|OWNER", Map.of("accountId", s(UUID.randomUUID().toString())));
        table.put("LOGIN#alice2|OWNER", Map.of("accountId", s(account.toString())));
        // alice2 는 LOGIN은 있으나 CRED의 loginId가 alice 이므로 불일치로 실패한다.
        String[][] cases = {
                {"unknown-user", password},
                {"alice", "wrong-password"},
                {"nocred", password},
                {"alice2", password},
                {"mismatch", password},
        };
        for (String[] c : cases) {
            clearInvocations(encoder, dynamo);
            assertThatThrownBy(() -> adapter.authenticate(c[0], c[1])).isInstanceOf(InvalidCredentialsException.class);
            verify(encoder, times(1)).matches(any(), any());
            verify(dynamo, times(3)).getItem(any(GetItemRequest.class));
        }
    }

    @Test
    void inputOutsideTheLengthRulesIsRejectedBeforeAnyRead() {
        String longPassword = "p".repeat(73);
        assertThatThrownBy(() -> adapter.authenticate("alice", longPassword)).isInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> adapter.authenticate(" ", password)).isInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> adapter.authenticate(null, password)).isInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> adapter.authenticate("alice", "")).isInstanceOf(InvalidCredentialsException.class);
        verify(dynamo, times(0)).getItem(any(GetItemRequest.class));
    }

    @Test
    void storageFailureIsNotDisguisedAsInvalidCredentials() {
        when(dynamo.getItem(any(GetItemRequest.class))).thenThrow(SdkException.builder().message("timeout").build());

        assertThatThrownBy(() -> adapter.authenticate("alice", password)).isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void malformedLoginAccountIdFailsClosed() {
        table.put("LOGIN#alice|OWNER", Map.of("accountId", s("not-a-uuid")));

        assertThatThrownBy(() -> adapter.authenticate("alice", password)).isInstanceOf(AccountStatusStoreException.class);
    }

    @Test
    void authenticateLogsEachFailureOnceWithoutTheReasonOrLoginId() {
        String[][] failures = {{"unknown-user", password}, {"alice", "wrong-password"}, {"alice", ""}};
        for (String[] failure : failures) {
            assertThat(logged(() -> assertThatThrownBy(() -> adapter.authenticate(failure[0], failure[1]))
                    .isInstanceOf(InvalidCredentialsException.class))).containsExactly("WARN Identity login failed");
        }
        assertThat(logged(() -> adapter.authenticate("alice", password))).isEmpty();
    }

    /** verify를 부르는 Use Case가 스스로 기록한다. 여기서도 남기면 한 번의 실패가 두 줄이 된다. */
    @Test
    void verifyLeavesTheFailureLogToItsCaller() {
        assertThat(logged(() -> assertThatThrownBy(() -> adapter.verify("alice", "wrong-password"))
                .isInstanceOf(InvalidCredentialsException.class))).isEmpty();
    }

    private static List<String> logged(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger("com.ranikunlabs");
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            action.run();
            return logs.list.stream().map(e -> e.getLevel() + " " + e.getFormattedMessage()).toList();
        } finally {
            logger.detachAppender(logs);
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
