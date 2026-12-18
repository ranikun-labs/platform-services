package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.adapter.audit.Slf4jDevAiAuditAdapter;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** DynamoDB 원장 기반 운영자 부여(RPL-446 후속). 실제 DynamoDB가 아니라 메모리 대체로 조건식 의미를 확인한다. */
class DynamoAccountStatusLedgerAdapterTest {

    private static final String STATUS = "acct-status";
    private static final String IDENTITY = "identity";
    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/session";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
    private final DynamoAccountStatusStoreAdapter store = new DynamoAccountStatusStoreAdapter(db, STATUS, IDENTITY, CLOCK);
    private final DynamoAccountStatusLedgerAdapter ledger = new DynamoAccountStatusLedgerAdapter(store, CLOCK);
    private final DevAiAccessService service = new DevAiAccessService(
            ledger, new DynamoCommittedGrantMirror(new DynamoAccountStatusMirrorAdapter(db, STATUS, CLOCK)),
            CLOCK, 0, new Slf4jDevAiAuditAdapter());

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    private static Map<String, AttributeValue> key(UUID id) {
        return Map.of("accountId", s(id.toString()));
    }

    private void seed(UUID id, String status, Long version, String devAi) {
        db.putRaw(STATUS, devAi == null
                ? Map.of("accountId", s(id.toString()), "accountStatus", s(status), "version", n(version))
                : Map.of("accountId", s(id.toString()), "accountStatus", s(status), "version", n(version), "devAiAccess", s(devAi)));
    }

    private long auditCount(UUID id) {
        return db.items(IDENTITY).stream()
                .filter(item -> item.get("pk").s().equals("ACCT#" + id) && item.get("action") != null
                        && "DEV_AI_GRANT".equals(item.get("action").s()))
                .count();
    }

    @Test
    void grantsActiveAccountWithoutValueAndWritesOneAuditInTheSameCommit() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, null);

        assertThat(service.grant(id, OPERATOR)).isEqualTo(GrantResult.COMPLETED);

        Map<String, AttributeValue> row = db.item(STATUS, key(id));
        assertThat(row.get("devAiAccess").s()).isEqualTo("GRANTED");
        assertThat(row.get("version").n()).isEqualTo("6");
        assertThat(auditCount(id)).isEqualTo(1);
    }

    @Test
    void secondGrantIsNoOpAndDoesNotMoveTheVersionOrAddAudit() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, null);
        service.grant(id, OPERATOR);

        assertThat(service.grant(id, OPERATOR)).isEqualTo(GrantResult.NO_OP);

        assertThat(db.item(STATUS, key(id)).get("version").n()).isEqualTo("6");
        assertThat(auditCount(id)).isEqualTo(1);
    }

    @Test
    void operatorMayGrantAgainAfterARevokeOnAnActiveAccount() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, "REVOKED");

        assertThat(service.grant(id, OPERATOR)).isEqualTo(GrantResult.COMPLETED);

        assertThat(db.item(STATUS, key(id)).get("devAiAccess").s()).isEqualTo("GRANTED");
    }

    @Test
    void refusesAccountThatIsNotActiveWithoutWriting() {
        UUID id = UUID.randomUUID();
        seed(id, "SUSPENDED", 5L, null);

        assertThat(service.grant(id, OPERATOR)).isEqualTo(GrantResult.REFUSED);

        assertThat(db.item(STATUS, key(id))).doesNotContainKey("devAiAccess");
        assertThat(db.item(STATUS, key(id)).get("version").n()).isEqualTo("5");
    }

    @Test
    void missingAccountRowThrowsNotFoundAndWritesNothing() {
        UUID id = UUID.randomUUID();

        assertThatThrownBy(() -> ledger.withLockedAccount(id, locked -> null))
                .isInstanceOf(AccountStatusNotFoundException.class);
        assertThat(db.itemCount(STATUS)).isZero();
    }

    @Test
    void versionRaceAtCommitFailsClosedAndNeverWritesGranted() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, null);

        assertThatThrownBy(() -> ledger.withLockedAccount(id, locked -> {
            // 읽은 뒤 다른 요청이 버전을 올렸다고 가정한다.
            db.setAttribute(STATUS, key(id), "version", n(9));
            locked.recordDevAiAccess("GRANTED", locked.version() + 1);
            return null;
        })).isInstanceOf(AccountStatusStoreException.class);

        assertThat(db.item(STATUS, key(id))).doesNotContainKey("devAiAccess");
        assertThat(db.item(STATUS, key(id)).get("version").n()).isEqualTo("9");
        assertThat(auditCount(id)).isZero();
    }

    // An unknown devAiAccess value is never overwritten by a grant (fail-closed at the condition).
    @Test
    void unknownDevAiValueIsNeverOverwrittenByAGrant() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, "FOO");

        assertThatThrownBy(() -> service.grant(id, OPERATOR)).isInstanceOf(AccountStatusStoreException.class);

        assertThat(db.item(STATUS, key(id)).get("devAiAccess").s()).isEqualTo("FOO");
        assertThat(db.item(STATUS, key(id)).get("version").n()).isEqualTo("5");
    }

    @Test
    void openRevokePendingMarkBlocksGrantAndWritesNothing() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, null);
        db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + id), "sk", s("REVOKE"), "createdAt", n(1)));

        assertThatThrownBy(() -> service.grant(id, OPERATOR)).isInstanceOf(AccountStatusStoreException.class);

        assertThat(db.item(STATUS, key(id))).doesNotContainKey("devAiAccess");
        assertThat(db.item(STATUS, key(id)).get("version").n()).isEqualTo("5");
    }

    @Test
    void ledgerRejectsWritesOtherThanGrantedAndVersionMovesBackwards() {
        UUID id = UUID.randomUUID();
        seed(id, "ACTIVE", 5L, null);

        assertThatThrownBy(() -> ledger.withLockedAccount(id, locked -> {
            locked.recordDevAiAccess("REVOKED", 6L);
            return null;
        })).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ledger.withLockedAccount(id, locked -> {
            locked.recordDevAiAccess("GRANTED", 5L);
            return null;
        })).isInstanceOf(IllegalStateException.class);
        assertThat(db.item(STATUS, key(id))).doesNotContainKey("devAiAccess");
    }
}
