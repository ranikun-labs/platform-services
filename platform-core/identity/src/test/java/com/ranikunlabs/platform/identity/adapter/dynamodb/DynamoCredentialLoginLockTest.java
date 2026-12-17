package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 계정별 연속 로그인 실패 제한(RPL-446). 실제 저장소 동작을 흉내 내는 InMemoryDynamoDb로 시험한다. */
class DynamoCredentialLoginLockTest {

    private static final String IDENTITY = "identity";
    private static final String PASSWORD = "correct-horse-1";
    private static final long T0 = 1_800_000_000L;

    private final UUID account = UUID.randomUUID();
    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final DynamoRefreshTokenAdapterTest.MutableClock clock =
            new DynamoRefreshTokenAdapterTest.MutableClock(Instant.ofEpochSecond(T0));
    private final DynamoCredentialAdapter adapter = new DynamoCredentialAdapter(db, IDENTITY, encoder, clock, 10, 900);

    DynamoCredentialLoginLockTest() {
        db.putRaw(IDENTITY, Map.of("pk", s("LOGIN#alice"), "sk", s("OWNER"), "accountId", s(account.toString())));
        db.putRaw(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"),
                "loginId", s("alice"), "passwordHash", s(encoder.encode(PASSWORD))));
    }

    @Test
    void correctLoginResetsTheConsecutiveFailureCount() {
        wrongTimes(9);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice"));
        wrongTimes(9);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice"));
    }

    @Test
    void theTenthConsecutiveWrongPasswordLocksAndTheRightPasswordIsRefused() {
        wrongTimes(10);
        assertThat(failureCount()).isEqualTo("10");
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD)).isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void lockEndsExactlyNineHundredSecondsAfterTheLimitIsReached() {
        wrongTimes(10); // 상한에 닿은 시각 T0 → 잠금 해제 T0+900
        clock.now = Instant.ofEpochSecond(T0 + 899);
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD)).isInstanceOf(InvalidCredentialsException.class);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice"));
    }

    @Test
    void wrongAndRightPasswordsGiveTheSameOutcomeWhileLocked() {
        wrongTimes(10);
        assertThatThrownBy(() -> adapter.authenticate("alice", "wrong-password"))
                .isExactlyInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> adapter.authenticate("alice", PASSWORD))
                .isExactlyInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void failuresWhileLockedDoNotExtendTheLock() {
        wrongTimes(10); // 잠금 해제 T0+900
        clock.now = Instant.ofEpochSecond(T0 + 500);
        wrongTimes(3);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice"));
    }

    @Test
    void afterTheLockEndsTheCountStartsAgainFromOne() {
        wrongTimes(10);
        clock.now = Instant.ofEpochSecond(T0 + 900);
        wrongTimes(1);
        assertThat(failureCount()).isEqualTo("1");
        wrongTimes(8); // 연속 9회: 아직 잠기지 않는다
        assertThat(adapter.authenticate("alice", PASSWORD)).isEqualTo(new AuthenticatedIdentity(account, "alice"));
    }

    private void wrongTimes(int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> adapter.authenticate("alice", "wrong-password"))
                    .isInstanceOf(InvalidCredentialsException.class);
        }
    }

    private String failureCount() {
        return db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("LOGINFAIL"))).get("failCount").n();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
