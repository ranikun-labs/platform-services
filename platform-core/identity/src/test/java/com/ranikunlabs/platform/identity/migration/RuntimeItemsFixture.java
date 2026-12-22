package com.ranikunlabs.platform.identity.migration;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountRegistrationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusMirrorAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoAccountStatusStoreAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoConsentConfirmTokenAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoCredentialAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoDevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoEmailVerificationAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoGoogleAccountAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoOAuthStateAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapter;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoTokenSessionAdapter;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.Registered;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.ConfirmResult;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort.OAuthState;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.OpenResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 런타임 어댑터로 DynamoDB Local(내장 서버)에 항목을 쓰고, 두 테이블 전체를 그대로 읽어 역변환 입력으로 준다.
 * 합성 데이터만 쓰고 실제 AWS에는 연결하지 않는다. 시험마다 {@link #reset}으로 테이블을 비운다.
 */
final class RuntimeItemsFixture implements AutoCloseable {

    static final long NOW = 1_800_000_000L;
    static final String PASSWORD = "synthetic-password";
    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final EmailIndexKeyProvider KEYS = new EmailIndexKeyProvider() {
        @Override
        public String keyId() {
            return "synthetic-key-1";
        }

        @Override
        public byte[] hmacKey() {
            byte[] key = new byte[32];
            Arrays.fill(key, (byte) 0x11);
            return key;
        }
    };
    static final HmacEmailIndexKeyer KEYER = new HmacEmailIndexKeyer(KEYS);

    private final DynamoDBProxyServer server;
    private final DynamoDbClient client;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final AccountStatusCommandService statusService;

    RuntimeItemsFixture() throws Exception {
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
        createTables();
        statusService = new AccountStatusCommandService(
                new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, CLOCK), CLOCK, 10);
    }

    @Override
    public void close() throws Exception {
        client.close();
        server.stop();
    }

    void reset() {
        client.deleteTable(b -> b.tableName(IDENTITY));
        client.deleteTable(b -> b.tableName(STATUS));
        createTables();
    }

    // ---- 런타임 쓰기 -----------------------------------------------------------------

    /** 이메일 가입만 한 INACTIVE 계정. */
    UUID signUp(String loginId, String email) {
        UUID id = UUID.randomUUID();
        assertThat(new DynamoAccountRegistrationAdapter(client, IDENTITY, STATUS, CLOCK, Duration.ofHours(24), 0, KEYER)
                .register(new NewPasswordAccount(id, email, loginId, encoder.encode(PASSWORD))))
                .isEqualTo(new Registered(id));
        return id;
    }

    /** 이메일 가입 뒤 코드 확인까지 마친 ACTIVE 계정. */
    UUID signUpVerified(String loginId, String email) {
        UUID id = signUp(loginId, email);
        verify(id, email);
        return id;
    }

    void verify(UUID id, String email) {
        var verification = new DynamoEmailVerificationAdapter(client, IDENTITY, STATUS, CLOCK, KEYER);
        assertThat(verification.issue(id, "synthetic-code-hash", NOW, NOW + 600, 0, 0, 0, null)).isTrue();
        assertThat(verification.reserveAttempt(id, 3, NOW)).isTrue();
        assertThat(verification.reserveEmailAttempt(email, NOW, 10, 86_400)).isTrue();
        assertThat(verification.confirm(id, "synthetic-code-hash", 3)).isEqualTo(ConfirmResult.CONFIRMED);
    }

    UUID googleSignUp(String subject, String email) {
        UUID id = UUID.randomUUID();
        assertThat(new DynamoGoogleAccountAdapter(client, IDENTITY, STATUS, CLOCK, KEYER, 0)
                .resolve(subject, email, id, NOW, true)).isEqualTo(new GoogleAccountPort.Created(id));
        return id;
    }

    /** 로그인 실패·성공, 일반 세션 회전, Dev AI 세션 회전·폐기를 남긴다. 계정은 ACTIVE이고 GRANTED여야 한다. */
    void useSessions(UUID id, String loginId) throws Exception {
        var credentials = new DynamoCredentialAdapter(client, IDENTITY, encoder, CLOCK, 5, 60, KEYS);
        assertThatThrownBy(() -> credentials.authenticate(loginId, "wrong")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> credentials.authenticate("nobody", "wrong")).isInstanceOf(Exception.class);
        assertThat(credentials.authenticate(loginId, PASSWORD).accountId()).isEqualTo(id);

        var expires = Instant.ofEpochSecond(NOW + 3_600).atOffset(ZoneOffset.UTC);
        var general = new DynamoTokenSessionAdapter(client, IDENTITY, STATUS, CLOCK, 0);
        general.replaceForAccount(id, "synthetic-general-1", expires);
        general.rotate(general.findByToken("synthetic-general-1").orElseThrow(), "synthetic-general-2", expires);

        var devAi = new DynamoRefreshTokenAdapter(client, IDENTITY, STATUS, CLOCK, 0);
        RefreshMaterial first = RefreshMaterial.fromRawToken("synthetic-devai-1");
        devAi.open(id, first);
        String family = devAi.resolveFamily(first).orElseThrow().familyId();
        devAi.rotate(first, RefreshMaterial.fromRawToken("synthetic-devai-2"));
        devAi.revokeFamily(id, family, "LOGOUT");
    }

    /** 계정에 묶이지 않는 임시 항목: Google 진입 상태, 동의 토큰, IP별 호출 횟수. */
    void useTransientStores(UUID id) {
        new DynamoOAuthStateAdapter(client, IDENTITY).save("a".repeat(64),
                new OAuthState("verifier", "nonce", null, null, null, null, "b".repeat(64), NOW + 300));
        new DynamoConsentConfirmTokenAdapter(client, IDENTITY, CLOCK)
                .issue(id, "client-1", "interaction-uid-0001", "c".repeat(64), "read");
        assertThat(new DynamoDevAiIpRateLimiter(client, IDENTITY, CLOCK, KEYS)
                .check("signup", "192.0.2.1", 5, 60).allowed()).isTrue();
    }

    /** 자격이 있는 상태로 만든다. 가입이 이미 자격을 줬으면 그대로 둔다. */
    void grant(UUID id) {
        statusService.grantDevAiAutomatically(id);
        assertThat(devAiAccess(id)).isEqualTo("GRANTED");
    }

    void operatorRevoke(UUID id) {
        assertThat(statusService.revokeDevAiByOperator(id, "arn:aws:sts::123456789012:assumed-role/ops/alice",
                "synthetic reason")).isEqualTo(AccountStatusCommandService.OperatorRevokeResult.REVOKED);
    }

    /** 이전한 상태 행처럼 마이크로초 보조 속성을 둔다. */
    void putUpdatedAtMicros(UUID id) {
        Map<String, AttributeValue> row = new HashMap<>(statusRow(id));
        row.put("updatedAtMicros", AttributeValue.fromN("1700000000123456"));
        client.putItem(b -> b.tableName(STATUS).item(row));
    }

    Map<String, AttributeValue> statusRow(UUID id) {
        return client.getItem(b -> b.tableName(STATUS).consistentRead(true)
                .key(Map.of("accountId", AttributeValue.fromS(id.toString())))).item();
    }

    /** 상태 행의 자격 값. 없으면 null이다. */
    String devAiAccess(UUID id) {
        AttributeValue value = client.getItem(b -> b.tableName(STATUS).consistentRead(true)
                .key(Map.of("accountId", AttributeValue.fromS(id.toString())))).item().get("devAiAccess");
        return value == null ? null : value.s();
    }

    void revoke(UUID id) {
        assertThat(statusService.revokeDevAi(id)).isEqualTo(AccountStatusCommandService.RevokeResult.REVOKED);
    }

    void regrant(UUID id) {
        assertThat(statusService.regrantDevAi(id)).isEqualTo(AccountStatusCommandService.RegrantResult.REGRANTED);
    }

    void block(UUID id) {
        statusService.block(id);
    }

    /** 정지를 푼다. 런타임처럼 상태와 버전만 바꾸고 마커는 그대로 둔다. */
    void unblock(UUID id) {
        DynamoAccountStatusMirrorAdapter mirror = new DynamoAccountStatusMirrorAdapter(client, STATUS, CLOCK);
        long version = mirror.read(id).orElseThrow().version();
        assertThat(mirror.activateIfSuspended(id, version, version + 1)).isTrue();
    }

    void markRevokePending(UUID id) {
        new DynamoAccountStatusStoreAdapter(client, STATUS, IDENTITY, CLOCK).markRevokePending(id);
    }

    /** 런타임이 쓰지 않는 모양까지 만든다. null이면 그 속성을 쓰지 않는다. */
    void overwriteStatus(UUID id, String accountStatus, String devAiAccess) {
        Map<String, AttributeValue> row = new HashMap<>(Map.of(
                "accountId", AttributeValue.fromS(id.toString()), "version", AttributeValue.fromN("5"),
                "updatedAt", AttributeValue.fromN(Long.toString(NOW))));
        if (accountStatus != null) {
            row.put("accountStatus", AttributeValue.fromS(accountStatus));
        }
        if (devAiAccess != null) {
            row.put("devAiAccess", AttributeValue.fromS(devAiAccess));
        }
        client.putItem(b -> b.tableName(STATUS).item(row));
    }

    void deleteStatus(UUID id) {
        client.deleteItem(b -> b.tableName(STATUS).key(Map.of("accountId", AttributeValue.fromS(id.toString()))));
    }

    boolean dynamoAllowsDevAi(UUID id) {
        return dynamoAllowsDevAi(id, NOW);
    }

    /** 런타임의 Dev AI 판정: 그 시각에 새 세션을 열 수 있으면 통과다. */
    boolean dynamoAllowsDevAi(UUID id, long issuedAt) {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(issuedAt), ZoneOffset.UTC);
        return new DynamoRefreshTokenAdapter(client, IDENTITY, STATUS, clock, 0)
                .open(id, RefreshMaterial.fromRawToken("probe-" + UUID.randomUUID())) instanceof OpenResult.Opened;
    }

    // ---- 전체 읽기 -------------------------------------------------------------------

    List<MigratedItem> dump() {
        List<MigratedItem> out = new ArrayList<>();
        client.scanPaginator(b -> b.tableName(IDENTITY).consistentRead(true)).items().forEach(item -> {
            Map<String, Object> attributes = plain(item);
            out.add(new MigratedItem(Table.IDENTITY, (String) attributes.remove("pk"), (String) attributes.remove("sk"),
                    attributes));
        });
        client.scanPaginator(b -> b.tableName(STATUS).consistentRead(true)).items().forEach(item -> {
            Map<String, Object> attributes = plain(item);
            out.add(new MigratedItem(Table.ACCOUNT_STATUS, (String) attributes.get("accountId"), null, attributes));
        });
        return out;
    }

    private static Map<String, Object> plain(Map<String, AttributeValue> item) {
        Map<String, Object> out = new HashMap<>();
        item.forEach((name, value) -> out.put(name, switch (value.type()) {
            case S -> value.s();
            case N -> Long.valueOf(value.n());
            case BOOL -> value.bool();
            default -> throw new IllegalStateException("unexpected attribute type " + value.type());
        }));
        return out;
    }

    private void createTables() {
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(string("pk"), string("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(string("accountId"))
                .keySchema(key("accountId", KeyType.HASH)));
    }

    private static AttributeDefinition string(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }
}
