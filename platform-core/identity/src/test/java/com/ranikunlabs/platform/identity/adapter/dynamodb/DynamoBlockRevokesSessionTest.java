package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenSessionPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-563: 계정 차단이 DynamoDB 세션 포트로 refresh 세션을 실제로 폐기하고, 차단 뒤 refresh 회전과 로그인이 거절된다.
 * Aurora 없이 DynamoDB 원장·미러·세션 어댑터만 쓴다(메모리 대체).
 */
class DynamoBlockRevokesSessionTest {

    private static final String STATUS = "acct-status";
    private static final String IDENTITY = "identity";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
    private static final OffsetDateTime EXP = OffsetDateTime.parse("2030-01-01T00:00:00Z");

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
    private final TokenSessionPort sessions = new DynamoTokenSessionAdapter(db, IDENTITY, STATUS, CLOCK, 0);
    private final AccountStatusTransitionService transitions = new AccountStatusTransitionService(
            new DynamoAccountStatusLedgerAdapter(new DynamoAccountStatusStoreAdapter(db, STATUS, IDENTITY, CLOCK), CLOCK, true),
            new DynamoAccountStatusMirrorAdapter(db, STATUS, CLOCK), sessions, CLOCK, 0);
    private final UUID account = UUID.randomUUID();

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private void seedActive() {
        db.putRaw(STATUS, Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"),
                "version", AttributeValue.builder().n("1").build()));
    }

    @Test
    void blockRevokesTheSessionSoRefreshRotationAndLoginAreRefused() {
        seedActive();
        sessions.replaceForAccount(account, "refresh-1", EXP);
        RefreshSession session = sessions.findByToken("refresh-1").orElseThrow();

        transitions.block(account);

        assertThat(sessions.findByToken("refresh-1")).isEmpty();
        assertThatThrownBy(() -> sessions.rotate(session, "refresh-2", EXP)).isInstanceOf(IllegalStateException.class);
        assertThat(sessions.findByToken("refresh-2")).isEmpty();
        assertThatThrownBy(() -> sessions.replaceForAccount(account, "refresh-3", EXP))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void blockingAnAccountWithoutASessionStillCompletes() {
        seedActive();

        transitions.block(account);

        assertThat(sessions.findByToken("refresh-1")).isEmpty();
    }

    @Test
    void blankStoredTokenHashFailsClosedInsteadOfThrowingNullPointer() {
        seedActive();
        sessions.replaceForAccount(account, "refresh-1", EXP);
        db.setAttribute(IDENTITY, Map.of("pk", s("GSESS#" + account), "sk", s("SESSION")), "tokenHash", s(" "));

        assertThatThrownBy(() -> sessions.replaceForAccount(account, "refresh-2", EXP))
                .isInstanceOf(TokenSessionStoreException.class);
        assertThatThrownBy(() -> sessions.findByToken("refresh-1")).isInstanceOf(TokenSessionStoreException.class);
    }

    @Test
    void missingStoredTokenHashFailsClosedInsteadOfThrowingNullPointer() {
        seedActive();
        sessions.replaceForAccount(account, "refresh-1", EXP);
        db.remove(IDENTITY, Map.of("pk", s("GSESS#" + account), "sk", s("SESSION")));
        db.putRaw(IDENTITY, Map.of("pk", s("GSESS#" + account), "sk", s("SESSION"),
                "schemaVersion", AttributeValue.builder().n("1").build()));

        assertThatThrownBy(() -> sessions.replaceForAccount(account, "refresh-2", EXP))
                .isInstanceOf(TokenSessionStoreException.class);
    }
}
