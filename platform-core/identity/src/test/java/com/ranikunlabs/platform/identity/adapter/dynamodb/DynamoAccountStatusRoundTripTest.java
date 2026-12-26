package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 계정 상태 기록의 왕복 정합성: 도메인 값 → DynamoDB 항목 → 도메인 값이 같은지 본다(RPL-601).
 *
 * <p>공개 경로(createIfAbsent·replaceIfUnchanged·replaceDevAiIfUnchanged → read)만 쓴다. 어댑터 본문은 고치지 않는다.
 * 값은 모두 고정된 합성 값이며 사람이나 실제 이메일 정보를 담지 않는다.
 * 마이크로초 규칙은 이 시험이 보호하지 않는다. 이 시험은 초 단위 시각 속성과 표식·버전·상태의 왕복만 본다.
 */
class DynamoAccountStatusRoundTripTest {

    private static final String STATUS = "acct-status";
    private static final String ACCOUNT_KEY = "accountId";
    private static final long EPOCH_SECOND = 1_800_000_000L;
    /** 123,456마이크로초를 가진 시계. 항목의 시각은 초 단위로 내림된 값이어야 한다. */
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(EPOCH_SECOND, 123_456_000L), ZoneOffset.UTC);

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(STATUS, List.of(ACCOUNT_KEY)));
    private final DynamoAccountStatusMirrorAdapter mirror = new DynamoAccountStatusMirrorAdapter(db, STATUS, CLOCK);

    private static Map<String, AttributeValue> key(UUID id) {
        return Map.of(ACCOUNT_KEY, AttributeValue.builder().s(id.toString()).build());
    }

    @Test
    void everyAccountStatusKindRoundTripsThroughTheItem() {
        for (AccountStatus status : AccountStatus.values()) {
            UUID id = UUID.randomUUID();
            AccountStatusMirror domain = new AccountStatusMirror(status, 0L, null, null);

            assertThat(mirror.createIfAbsent(id, domain)).isTrue();
            assertThat(mirror.read(id)).contains(domain);
        }
    }

    @Test
    void boundaryVersionAndZeroMarkersSurviveWithoutTurningIntoNull() {
        UUID id = UUID.randomUUID();
        AccountStatusMirror domain = new AccountStatusMirror(AccountStatus.INACTIVE, Long.MAX_VALUE, 0L, Long.MAX_VALUE - 1);

        assertThat(mirror.createIfAbsent(id, domain)).isTrue();

        AccountStatusMirror back = mirror.read(id).orElseThrow();
        assertThat(back).isEqualTo(domain);
        // 0은 "표식 없음"(null)과 다른 값이다. 저장 뒤에도 0으로 남아야 한다.
        assertThat(back.revokedAfter()).isZero();
    }

    @Test
    void absentMarkersStayNullWhileTheOtherMarkerKeepsItsValue() {
        UUID onlyRevoked = UUID.randomUUID();
        UUID onlyMcp = UUID.randomUUID();
        AccountStatusMirror revokedOnly = new AccountStatusMirror(AccountStatus.SUSPENDED, 3L, 1_700_000_000L, null);
        AccountStatusMirror mcpOnly = new AccountStatusMirror(AccountStatus.ACTIVE, 4L, null, 1_700_000_001L);

        assertThat(mirror.createIfAbsent(onlyRevoked, revokedOnly)).isTrue();
        assertThat(mirror.createIfAbsent(onlyMcp, mcpOnly)).isTrue();

        assertThat(db.item(STATUS, key(onlyRevoked))).doesNotContainKey("mcpRevokedAfter");
        assertThat(db.item(STATUS, key(onlyMcp))).doesNotContainKey("revokedAfter");
        assertThat(mirror.read(onlyRevoked)).contains(revokedOnly);
        assertThat(mirror.read(onlyMcp)).contains(mcpOnly);
    }

    @Test
    void timeAttributeIsWrittenAsEpochSeconds() {
        UUID id = UUID.randomUUID();

        assertThat(mirror.createIfAbsent(id, new AccountStatusMirror(AccountStatus.ACTIVE, 0L, 1_800_000_000L, null))).isTrue();

        assertThat(db.item(STATUS, key(id)).get("updatedAt").n()).isEqualTo(Long.toString(EPOCH_SECOND));
    }

    @Test
    void recordsWrittenInTheSameSecondStayIndependent() {
        // 시계가 고정돼 있어 세 기록의 updatedAt이 같다. 값은 서로 섞이면 안 된다.
        UUID active = UUID.randomUUID();
        UUID suspended = UUID.randomUUID();
        UUID withdrawn = UUID.randomUUID();
        AccountStatusMirror a = new AccountStatusMirror(AccountStatus.ACTIVE, 1L, null, null);
        AccountStatusMirror s = new AccountStatusMirror(AccountStatus.SUSPENDED, 2L, 1_800_000_000L, null);
        AccountStatusMirror w = new AccountStatusMirror(AccountStatus.WITHDRAWN, 3L, 1_800_000_000L, 1_800_000_000L);

        assertThat(mirror.createIfAbsent(active, a)).isTrue();
        assertThat(mirror.createIfAbsent(suspended, s)).isTrue();
        assertThat(mirror.createIfAbsent(withdrawn, w)).isTrue();

        assertThat(mirror.read(active)).contains(a);
        assertThat(mirror.read(suspended)).contains(s);
        assertThat(mirror.read(withdrawn)).contains(w);
        assertThat(db.item(STATUS, key(active)).get("updatedAt").n())
                .isEqualTo(db.item(STATUS, key(withdrawn)).get("updatedAt").n());
    }

    @Test
    void devAiCopyRoundTripsOnlyThroughItsOwnWritePath() {
        UUID id = UUID.randomUUID();
        AccountStatusMirror created = new AccountStatusMirror(AccountStatus.ACTIVE, 5L, null, null);
        assertThat(mirror.createIfAbsent(id, created)).isTrue();
        assertThat(mirror.read(id)).contains(created);

        assertThat(mirror.replaceDevAiIfUnchanged(id, created, "GRANTED", 6L, null)).isTrue();
        AccountStatusMirror granted = new AccountStatusMirror(AccountStatus.ACTIVE, 6L, null, null, "GRANTED");
        assertThat(mirror.read(id)).contains(granted);

        assertThat(mirror.replaceDevAiIfUnchanged(id, granted, "REVOKED", 7L, 900L)).isTrue();
        assertThat(mirror.read(id)).contains(new AccountStatusMirror(AccountStatus.ACTIVE, 7L, null, 900L, "REVOKED"));
    }

    @Test
    void revokedCopyKeepsItsRevocationTimesThroughTheRoundTrip() {
        UUID id = UUID.randomUUID();
        long revokedAt = 1_700_000_000L;
        long mcpRevokedAt = 1_700_000_500L;
        AccountStatusMirror revoked = new AccountStatusMirror(AccountStatus.SUSPENDED, 4L, revokedAt, mcpRevokedAt);
        assertThat(mirror.createIfAbsent(id, revoked)).isTrue();
        assertThat(mirror.read(id)).contains(revoked);

        // Dev AI 복사본을 REVOKED로 바꿔도 회수 시각 두 개는 그대로 남아야 한다.
        assertThat(mirror.replaceDevAiIfUnchanged(id, revoked, "REVOKED", 5L, null)).isTrue();

        AccountStatusMirror back = mirror.read(id).orElseThrow();
        assertThat(back).isEqualTo(new AccountStatusMirror(AccountStatus.SUSPENDED, 5L, revokedAt, mcpRevokedAt, "REVOKED"));
        assertThat(back.revokedAfter()).isEqualTo(revokedAt);
        assertThat(back.mcpRevokedAfter()).isEqualTo(mcpRevokedAt);
        assertThat(back.devAiGranted()).isFalse();
    }

    @Test
    void statusReplaceRoundTripsAndAStaleExpectedValueWritesNothing() {
        UUID id = UUID.randomUUID();
        AccountStatusMirror created = new AccountStatusMirror(AccountStatus.ACTIVE, 1L, 100L, 200L);
        assertThat(mirror.createIfAbsent(id, created)).isTrue();

        AccountStatusMirror next = new AccountStatusMirror(AccountStatus.SUSPENDED, 2L, 300L, 300L);
        assertThat(mirror.replaceIfUnchanged(id, created, next)).isTrue();
        assertThat(mirror.read(id)).contains(next);

        // 읽은 뒤 버전이 바뀌었다고 가정한 낡은 기대값은 쓰지 않고 false만 돌려준다(fail-closed).
        AccountStatusMirror stale = new AccountStatusMirror(AccountStatus.ACTIVE, 1L, 100L, 200L);
        assertThat(mirror.replaceIfUnchanged(id, stale, new AccountStatusMirror(AccountStatus.ACTIVE, 9L, 400L, 400L)))
                .isFalse();
        assertThat(mirror.read(id)).contains(next);
    }
}
