package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RegrantResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RestoredWithdrawal;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.Audit;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 정지, 정지 해제, 탈퇴 처리(부록 N.2 W2)를 실제 DynamoDB 엔진(내장 DynamoDB Local)에 대고 시험한다. Docker는 필요 없다. */
class DynamoOperatorStatusLocalTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 10;
    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/ops/session-1";
    private static final String REASON = "승인 티켓 기준";
    private static final String STATUS = "account-status";
    private static final String IDENTITY = "identity";

    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;
    private static DynamoAccountStatusStoreAdapter store;
    private static AccountStatusCommandService service;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + port))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        createTable(STATUS, "accountId");
        createTable(IDENTITY, "pk", "sk");
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        store = new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, clock);
        service = new AccountStatusCommandService(store, clock, SKEW);
    }

    private static void createTable(String name, String... keys) {
        client.createTable(table -> table.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(Stream.of(keys).map(key -> software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
                        .builder().attributeName(key).attributeType(ScalarAttributeType.S).build()).toList())
                .keySchema(Stream.of(keys).map(key -> software.amazon.awssdk.services.dynamodb.model.KeySchemaElement.builder()
                        .attributeName(key).keyType(key.equals(keys[0]) ? KeyType.HASH : KeyType.RANGE).build()).toList()));
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    private static OperatorStatusResult change(UUID account, OperatorStatusCommand command, Long version) {
        return service.changeStatusByOperator(account, command, OPERATOR, REASON, version);
    }

    @Test
    void suspendRaisesBothMarkersAndUnsuspendKeepsThem() {
        UUID account = devAiAccount("ACTIVE", "GRANTED", 3);
        set(account, "updatedAtMicros", 1);

        assertThat(change(account, OperatorStatusCommand.SUSPEND, null)).isEqualTo(OperatorStatusResult.CHANGED);
        assertThat(row(account)).containsEntry("updatedAt", n(NOW)).doesNotContainKey("updatedAtMicros");
        assertThat(store.read(account)).contains(
                new AccountStatusMirror(AccountStatus.SUSPENDED, 4, NOW + SKEW, NOW + SKEW, "GRANTED"));
        assertThat(change(account, OperatorStatusCommand.SUSPEND, null)).isEqualTo(OperatorStatusResult.ALREADY_DONE);

        assertThat(change(account, OperatorStatusCommand.UNSUSPEND, null)).isEqualTo(OperatorStatusResult.CHANGED);
        assertThat(store.read(account)).contains(
                new AccountStatusMirror(AccountStatus.ACTIVE, 5, NOW + SKEW, NOW + SKEW, "GRANTED"));
        assertThat(change(account, OperatorStatusCommand.UNSUSPEND, null)).isEqualTo(OperatorStatusResult.ALREADY_DONE);

        assertThat(audits(account)).extracting(a -> a.get("action").s())
                .containsExactlyInAnyOrder("DEV_AI_SUSPEND", "DEV_AI_UNSUSPEND");
        assertThat(audits(account)).allSatisfy(a -> {
            assertThat(a.get("actor").s()).isEqualTo(OPERATOR);
            assertThat(a.get("reason").s()).isEqualTo(REASON);
            assertThat(a.get("sk").s()).startsWith("AUDIT#%010d#".formatted(NOW));
        });
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,GRANTED", "SUSPENDED,GRANTED", "SUSPENDED,REVOKED", "ACTIVE,"})
    void withdrawWritesEverythingAtOnceAndNeverMovesAHigherMarkerBack(String from, String access) {
        UUID account = devAiAccount(from, access, 3);
        set(account, "mcpRevokedAfter", NOW + 5_000);

        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 3L)).isEqualTo(OperatorStatusResult.CHANGED);

        assertThat(store.read(account)).contains(
                new AccountStatusMirror(AccountStatus.WITHDRAWN, 4, NOW + SKEW, NOW + 5_000, "REVOKED"));
        assertThat(row(account).get("withdrawnAt").n()).isEqualTo(Long.toString(NOW));
        assertThat(audits(account)).extracting(a -> a.get("action").s()).containsExactly("DEV_AI_WITHDRAW");
    }

    /** 부록 N.5의 4, N-T25: 복원된 계정에는 대장의 처음 탈퇴 시각을 다시 쓴다. 두 회수 시각은 지금 기준이고 더 높은 값은 낮추지 않는다. */
    @Test
    void aRestoredWithdrawalKeepsTheFirstTimeAndNeverLowersAMarker() {
        long first = NOW - 95 * 86_400L;
        var restored = new RestoredWithdrawal("DSR-20261001-0001", Instant.ofEpochSecond(first));
        UUID account = devAiAccount("ACTIVE", "GRANTED", 3);
        set(account, "mcpRevokedAfter", NOW + 5_000);

        assertThat(withdrawRestored(account, 3L, restored)).isEqualTo(OperatorStatusResult.CHANGED);

        assertThat(store.read(account)).contains(
                new AccountStatusMirror(AccountStatus.WITHDRAWN, 4, NOW + SKEW, NOW + 5_000, "REVOKED"));
        assertThat(row(account).get("withdrawnAt").n()).isEqualTo(Long.toString(first));
        assertThat(audits(account)).singleElement().satisfies(a -> {
            assertThat(a.get("action").s()).isEqualTo("DEV_AI_WITHDRAW_RESTORED");
            assertThat(a.get("at").n()).isEqualTo(Long.toString(NOW));
            assertThat(a.get("reason").s()).isEqualTo("복원 재적용 DSR-20261001-0001: " + REASON);
        });
    }

    @Test
    void aRestoredWithdrawalNeverReplacesAnExistingTimeAndNeedsAPastOne() {
        var restored = new RestoredWithdrawal("DSR-20261001-0001", Instant.ofEpochSecond(NOW - 1_000));
        UUID withdrawn = devAiAccount("ACTIVE", "GRANTED", 1);
        assertThat(change(withdrawn, OperatorStatusCommand.WITHDRAW, 1L)).isEqualTo(OperatorStatusResult.CHANGED);
        UUID odd = devAiAccount("ACTIVE", "GRANTED", 1);
        set(odd, "withdrawnAt", NOW - 5);
        UUID active = devAiAccount("ACTIVE", "GRANTED", 1);
        var before = List.of(row(withdrawn), row(odd), row(active));

        assertThat(withdrawRestored(withdrawn, 2L, restored)).isEqualTo(OperatorStatusResult.ALREADY_DONE);
        assertThatThrownBy(() -> withdrawRestored(odd, 1L, restored)).isInstanceOf(RuntimeException.class);
        assertThat(withdrawRestored(active, 9L, restored)).isEqualTo(OperatorStatusResult.VERSION_CHANGED);
        for (long notPast : new long[] {NOW, NOW + 1}) {
            assertThatThrownBy(() -> withdrawRestored(active, 1L,
                    new RestoredWithdrawal("DSR-20261001-0001", Instant.ofEpochSecond(notPast)))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service.changeStatusByOperator(active, OperatorStatusCommand.SUSPEND, OPERATOR, REASON, null, restored))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RestoredWithdrawal(null, Instant.EPOCH)).isInstanceOf(IllegalArgumentException.class);

        assertThat(List.of(row(withdrawn), row(odd), row(active))).isEqualTo(before);
        assertThat(audits(odd)).isEmpty();
        assertThat(audits(active)).isEmpty();
    }

    private static OperatorStatusResult withdrawRestored(UUID account, long version, RestoredWithdrawal restored) {
        return service.changeStatusByOperator(account, OperatorStatusCommand.WITHDRAW, OPERATOR, REASON, version, restored);
    }

    /** 부록 N.1: WITHDRAWN은 종단이다. 어떤 운영자 명령이나 부여도 행을 바꾸지 못한다. */
    @Test
    void withdrawnAccountCanNeverComeBack() {
        UUID account = devAiAccount("ACTIVE", "GRANTED", 1);
        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 1L)).isEqualTo(OperatorStatusResult.CHANGED);
        Map<String, AttributeValue> before = row(account);

        assertThat(change(account, OperatorStatusCommand.UNSUSPEND, null)).isEqualTo(OperatorStatusResult.NOT_ALLOWED);
        assertThat(change(account, OperatorStatusCommand.SUSPEND, null)).isEqualTo(OperatorStatusResult.NOT_ALLOWED);
        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 1L)).isEqualTo(OperatorStatusResult.ALREADY_DONE);
        assertThat(service.regrantDevAi(account)).isEqualTo(RegrantResult.NOT_ELIGIBLE);
        assertThat(service.grantDevAiAutomatically(account)).isFalse();
        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.commitOperatorGrant(account, 2, 3, audit())).isEqualTo(WriteResult.CONDITION_FAILED);
        assertThatThrownBy(() -> service.block(account)).isInstanceOf(RuntimeException.class);

        assertThat(row(account)).isEqualTo(before);
        assertThat(audits(account)).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"INACTIVE,SUSPEND", "INACTIVE,UNSUSPEND", "INACTIVE,WITHDRAW"})
    void unverifiedAccountIsNotATarget(String from, OperatorStatusCommand command) {
        UUID account = devAiAccount(from, null, 1);
        assertThat(change(account, command, 1L)).isEqualTo(OperatorStatusResult.NOT_ALLOWED);
        assertThat(row(account).get("version").n()).isEqualTo("1");
        assertThat(audits(account)).isEmpty();
    }

    @Test
    void accountWithoutADevAiSignupOrWithoutARowIsNeverWritten() {
        UUID other = UUID.randomUUID();
        put(other, "ACTIVE", "GRANTED", 1);
        for (OperatorStatusCommand command : List.of(OperatorStatusCommand.SUSPEND, OperatorStatusCommand.WITHDRAW)) {
            assertThat(change(other, command, 1L)).isEqualTo(OperatorStatusResult.NOT_ALLOWED);
        }
        assertThat(row(other).get("version").n()).isEqualTo("1");
        assertThat(audits(other)).isEmpty();
        UUID missing = UUID.randomUUID();
        assertThat(change(missing, OperatorStatusCommand.SUSPEND, null)).isEqualTo(OperatorStatusResult.NOT_FOUND);
        assertThat(row(missing)).isEmpty();
    }

    @Test
    void withdrawNeedsTheVersionTheOperatorSaw() {
        UUID account = devAiAccount("ACTIVE", "GRANTED", 4);
        assertThatThrownBy(() -> change(account, OperatorStatusCommand.WITHDRAW, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 3L)).isEqualTo(OperatorStatusResult.VERSION_CHANGED);
        assertThat(row(account).get("accountStatus").s()).isEqualTo("ACTIVE");
        assertThatThrownBy(() -> service.changeStatusByOperator(account, OperatorStatusCommand.SUSPEND, "someone", REASON, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.changeStatusByOperator(account, OperatorStatusCommand.SUSPEND, OPERATOR, "a@b.c", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(audits(account)).isEmpty();
    }

    /** 읽은 뒤 상태, version, 마커 중 하나라도 바뀌면 상태도 감사도 쓰지 않는다. */
    @Test
    void staleReadWritesNothing() {
        AccountStatusMirror read = new AccountStatusMirror(AccountStatus.SUSPENDED, 3, null, null, "GRANTED");
        for (Map.Entry<String, AttributeValue> change : Map.of(
                "accountStatus", s("ACTIVE"), "version", n(4), "revokedAfter", n(NOW), "mcpRevokedAfter", n(NOW),
                "withdrawnAt", n(1)).entrySet()) {
            UUID account = devAiAccount("SUSPENDED", "GRANTED", 3);
            Map<String, AttributeValue> changed = new HashMap<>(row(account));
            changed.put(change.getKey(), change.getValue());
            client.putItem(p -> p.tableName(STATUS).item(changed));

            assertThat(store.changeStatusByOperator(account, read, AccountStatus.WITHDRAWN, NOW, NOW, audit()))
                    .as(change.getKey()).isEqualTo(WriteResult.CONDITION_FAILED);
            assertThat(row(account)).isEqualTo(changed);
            assertThat(audits(account)).isEmpty();
        }
    }

    /** 시계 오차 허용값이 0이고 처리 중에 초가 바뀌어도 탈퇴 시각이 폐기 시각보다 늦지 않다(부록 N.2 W3). */
    @Test
    void withdrawnAtIsNeverLaterThanTheMarkersWhenTheSecondChanges() {
        UUID account = devAiAccount("ACTIVE", "GRANTED", 1);
        var seconds = new java.util.concurrent.atomic.AtomicLong(NOW);
        Clock ticking = new Clock() {
            @Override
            public Instant instant() {
                return Instant.ofEpochSecond(seconds.getAndIncrement());
            }

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }
        };
        var noSkew = new AccountStatusCommandService(
                new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, ticking), ticking, 0);

        assertThat(noSkew.changeStatusByOperator(account, OperatorStatusCommand.WITHDRAW, OPERATOR, REASON, 1L))
                .isEqualTo(OperatorStatusResult.CHANGED);

        String withdrawnAt = row(account).get("withdrawnAt").n();
        assertThat(row(account).get("revokedAfter").n()).isEqualTo(withdrawnAt);
        assertThat(row(account).get("mcpRevokedAfter").n()).isEqualTo(withdrawnAt);
    }

    @Test
    void withdrawClosesAnOpenRevokeMarkAndARerunClosesALateOne() {
        UUID account = devAiAccount("ACTIVE", "GRANTED", 1);
        store.markRevokePending(account);
        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 1L)).isEqualTo(OperatorStatusResult.CHANGED);
        DynamoRevokePendingAdapter pending = new DynamoRevokePendingAdapter(client, IDENTITY);
        assertThat(pending.isOpen(account)).isFalse();
        store.markRevokePending(account);
        assertThat(change(account, OperatorStatusCommand.WITHDRAW, 1L)).isEqualTo(OperatorStatusResult.ALREADY_DONE);
        assertThat(pending.isOpen(account)).isFalse();
    }

    /** 정지 해제와 탈퇴가 겹치면 어떤 순서로 끝나도 WITHDRAWN이 되살아나지 않는다(N.4). */
    @Test
    void unsuspendRacingWithdrawNeverRevivesAWithdrawnAccount() throws Exception {
        for (int round = 0; round < 20; round++) {
            UUID account = devAiAccount("SUSPENDED", "GRANTED", 1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                List<Callable<OperatorStatusResult>> both = List.of(
                        () -> change(account, OperatorStatusCommand.UNSUSPEND, null),
                        () -> change(account, OperatorStatusCommand.WITHDRAW, 1L));
                var results = pool.invokeAll(both);
                boolean withdrawn = results.get(1).get() == OperatorStatusResult.CHANGED;
                assertThat(row(account).get("accountStatus").s()).isEqualTo(withdrawn ? "WITHDRAWN" : "ACTIVE");
                assertThat(results.get(0).get()).isEqualTo(
                        withdrawn ? OperatorStatusResult.NOT_ALLOWED : OperatorStatusResult.CHANGED);
            }
        }
    }

    private static Audit audit() {
        return new Audit("TEST", Instant.ofEpochSecond(NOW), OPERATOR, REASON);
    }

    private static UUID devAiAccount(String status, String access, long version) {
        UUID account = UUID.randomUUID();
        put(account, status, access, version);
        client.putItem(p -> p.tableName(IDENTITY).item(Map.of("pk", s("ACCT#" + account), "sk", s("PROFILE"))));
        return account;
    }

    private static void put(UUID account, String status, String access, long version) {
        Map<String, AttributeValue> item = new HashMap<>(Map.of(
                "accountId", s(account.toString()), "accountStatus", s(status), "version", n(version)));
        if (access != null) {
            item.put("devAiAccess", s(access));
        }
        client.putItem(p -> p.tableName(STATUS).item(item));
    }

    private static void set(UUID account, String name, long value) {
        Map<String, AttributeValue> item = new HashMap<>(row(account));
        item.put(name, n(value));
        client.putItem(p -> p.tableName(STATUS).item(item));
    }

    private static Map<String, AttributeValue> row(UUID account) {
        return client.getItem(g -> g.tableName(STATUS).key(Map.of("accountId", s(account.toString()))).consistentRead(true)).item();
    }

    private static List<Map<String, AttributeValue>> audits(UUID account) {
        return client.query(q -> q.tableName(IDENTITY).keyConditionExpression("pk = :pk AND begins_with(sk, :audit)")
                .expressionAttributeValues(Map.of(":pk", s("ACCT#" + account), ":audit", s("AUDIT#")))).items();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
