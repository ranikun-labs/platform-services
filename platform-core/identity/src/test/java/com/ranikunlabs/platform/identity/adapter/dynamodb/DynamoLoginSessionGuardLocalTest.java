package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.AuthServiceImpl;
import com.ranikunlabs.platform.identity.application.AuthTokenIssuanceService;
import com.ranikunlabs.platform.identity.application.port.AccountStatusPort;
import com.ranikunlabs.platform.identity.application.port.AuthTokenBundle;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityClaims;
import com.ranikunlabs.platform.identity.application.port.CRMIdentityProjectionPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.TokenBlacklistPort;
import com.ranikunlabs.platform.identity.application.port.TokenLifecycleException;
import com.ranikunlabs.platform.identity.application.port.TokenProviderPort;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 규칙: 갱신할 수 없는 세션은 로그인 성공으로 답하지 않고, 확인한 비밀번호가 세션 저장 때까지 그대로여야 한다(RPL-559).
 * 로그인·갱신 Use Case를 실제 엔진(DynamoDB Local)과 Identity 역할의 동작만으로 실행한다. 합성 데이터만 쓴다.
 */
class DynamoLoginSessionGuardLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final long NOW = 1_800_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final OffsetDateTime EXP = OffsetDateTime.parse("2030-01-01T00:00:00Z");
    private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4);
    private static final CRMIdentityClaims CLAIMS =
            new CRMIdentityClaims(UUID.randomUUID(), "MANAGER", UUID.randomUUID());
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private final UUID account = UUID.randomUUID();
    private final String login = account + "@example.test";
    private final TokenProviderPort tokens = mock(TokenProviderPort.class);
    /** 비밀번호 확인(또는 세션 찾기)이 끝난 뒤, 세션을 쓰기 전에 실행된다. */
    private Runnable beforeSessionWrite = () -> { };

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder().endpointOverride(URI.create("http://localhost:" + port)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("pk"), attribute("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("accountId")).keySchema(key("accountId", KeyType.HASH)));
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

    @BeforeEach
    void account() {
        put(IDENTITY, Map.of("pk", s("LOGIN#" + login), "sk", s("OWNER"), "accountId", s(account.toString())));
        putCredential("old-password", 1L);
        put(STATUS, Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"), "version", n(1)));
        AtomicInteger issued = new AtomicInteger();
        when(tokens.generateRefreshToken(any())).thenAnswer(call -> "refresh-" + issued.incrementAndGet() + "-" + account);
        when(tokens.generateAccessToken(any(), any(), any(), any())).thenReturn("access");
        when(tokens.getRefreshTokenExpiryDate()).thenReturn(EXP);
        when(tokens.validateToken(anyString())).thenReturn(true);
        when(tokens.getAccountIdFromToken(anyString())).thenReturn(account);
    }

    // ---- 로그인과 폐기 시각 -----------------------------------------------------------

    /** 폐기 시각은 시계 오차만큼 앞서 기록된다. 그 안의 로그인은 거절되고 세션이 남지 않는다. */
    @ParameterizedTest
    @ValueSource(longs = {NOW, NOW + 10})
    void aLoginAtOrBeforeTheRevocationTimeIsRefused(long revokedAfter) {
        revokeAt(revokedAfter);

        assertThatThrownBy(() -> auth(client).login(login, "old-password")).isInstanceOf(InvalidCredentialsException.class);
        assertThatThrownBy(() -> issuance(client).issue(account, CLAIMS)).isInstanceOf(InvalidCredentialsException.class);

        assertThat(sessionRow()).isEmpty();
    }

    @Test
    void aLoginAfterTheRevocationTimeCanBeRefreshed() {
        revokeAt(NOW - 1);

        AuthTokenBundle tokens = auth(client).login(login, "old-password");

        assertThat(auth(client).refreshToken(tokens.refreshToken())).isNotNull();
    }

    // ---- 비밀번호 확인과 세션 저장 사이의 변경 -------------------------------------------

    @Test
    void aPasswordChangedAfterTheCheckStopsTheLogin() {
        beforeSessionWrite = this::changePassword;

        assertThatThrownBy(() -> auth(client).login(login, "old-password")).isInstanceOf(InvalidCredentialsException.class);
        assertThat(sessionRow()).isEmpty();

        beforeSessionWrite = () -> { };
        assertThat(auth(client).login(login, "new-password")).isNotNull();
    }

    /** 버전이 없는 옛 행도 같다. 버전이 생기면 바뀐 것이다. */
    @Test
    void aCredentialWithoutAVersionLogsInUnlessItChanges() {
        putCredential("old-password", null);
        assertThat(auth(client).login(login, "old-password")).isNotNull();
        Map<String, AttributeValue> before = sessionRow();

        beforeSessionWrite = this::changePassword;

        assertThatThrownBy(() -> auth(client).login(login, "old-password")).isInstanceOf(InvalidCredentialsException.class);
        assertThat(sessionRow()).isEqualTo(before);
    }

    @Test
    void aCredentialRemovedAfterTheCheckStopsTheLogin() {
        beforeSessionWrite = () -> client.deleteItem(b -> b.tableName(IDENTITY).key(credentialKey()));

        assertThatThrownBy(() -> auth(client).login(login, "old-password")).isInstanceOf(InvalidCredentialsException.class);
        assertThat(sessionRow()).isEmpty();
    }

    /** 비밀번호를 쓰지 않는 로그인은 자격증명 행이 없어도 세션을 연다. */
    @Test
    void aLoginWithoutAPasswordNeedsNoCredential() {
        client.deleteItem(b -> b.tableName(IDENTITY).key(credentialKey()));

        assertThat(issuance(client).issue(account, CLAIMS)).isNotNull();
        assertThat(sessionRow()).isNotEmpty();
    }

    @Test
    void unknownLoginIdsAndWrongPasswordsKeepTheSameRefusal() {
        for (String unknown : new String[] {"nobody@example.test", " ", "x".repeat(3_000)}) {
            assertThatThrownBy(() -> auth(client).login(unknown, "old-password")).isInstanceOf(InvalidCredentialsException.class);
        }
        assertThatThrownBy(() -> auth(client).login(login, "wrong")).isInstanceOf(InvalidCredentialsException.class);
    }

    // ---- 갱신 직전의 폐기와 저장소 장애 --------------------------------------------------

    @Test
    void aRevocationJustBeforeRotationAnswersLikeAnInvalidRefreshToken() {
        String refresh = auth(client).login(login, "old-password").refreshToken();
        beforeSessionWrite = () -> revokeAt(NOW);

        assertThatThrownBy(() -> auth(client).refreshToken(refresh))
                .isInstanceOfSatisfying(TokenLifecycleException.class, refused ->
                        assertThat(refused.reason()).isEqualTo(TokenLifecycleException.Reason.INVALID_REFRESH_TOKEN));
    }

    @Test
    void aStorageFailureDuringRotationStaysAFailure() {
        String refresh = auth(client).login(login, "old-password").refreshToken();

        assertThatThrownBy(() -> auth(failingTransactions()).refreshToken(refresh))
                .isInstanceOf(TokenSessionStoreException.class);
        assertThat(auth(client).refreshToken(refresh)).isNotNull();
    }

    // ---- 도우미 ----------------------------------------------------------------------

    private AuthServiceImpl auth(DynamoDbClient dynamo) {
        CRMIdentityProjectionPort claims = mock(CRMIdentityProjectionPort.class);
        when(claims.getIdentityClaims(account)).thenAnswer(call -> {
            beforeSessionWrite.run();
            return CLAIMS;
        });
        AccountStatusPort statuses = mock(AccountStatusPort.class);
        when(statuses.findStatus(account)).thenReturn(Optional.of(AccountStatus.ACTIVE));
        DynamoDbClient bounded = new IamBoundedDynamoDb(dynamo).client();
        return new AuthServiceImpl(
                new DynamoCredentialAdapter(bounded, IDENTITY, ENCODER, CLOCK, 10, 900, new FixedKey()),
                claims, sessions(dynamo), tokens, mock(TokenBlacklistPort.class), statuses, CLOCK, issuance(dynamo),
                Optional.of(new DynamoCredentialCheckpointReader(bounded, IDENTITY)));
    }

    private AuthTokenIssuanceService issuance(DynamoDbClient dynamo) {
        return new AuthTokenIssuanceService(tokens, sessions(dynamo));
    }

    private static DynamoTokenSessionAdapter sessions(DynamoDbClient dynamo) {
        return new DynamoTokenSessionAdapter(new IamBoundedDynamoDb(dynamo).client(), IDENTITY, STATUS, CLOCK, 1);
    }

    private void changePassword() {
        new DynamoPasswordCredentialUpdateAdapter(client, IDENTITY, STATUS, ENCODER, 1)
                .updatePassword(account, "new-password");
    }

    private void revokeAt(long epochSeconds) {
        client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(account.toString())))
                .updateExpression("SET revokedAfter = :ra").expressionAttributeValues(Map.of(":ra", n(epochSeconds))));
    }

    private void putCredential(String password, Long version) {
        Map<String, AttributeValue> row = new HashMap<>(credentialKey());
        row.putAll(Map.of("loginId", s(login), "passwordHash", s(ENCODER.encode(password))));
        if (version != null) {
            row.put("credentialRevision", n(version));
        }
        put(IDENTITY, row);
    }

    private Map<String, AttributeValue> credentialKey() {
        return Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"));
    }

    private Map<String, AttributeValue> sessionRow() {
        return client.getItem(b -> b.tableName(IDENTITY).consistentRead(true)
                .key(Map.of("pk", s("GSESS#" + account), "sk", s("SESSION")))).item();
    }

    private static DynamoDbClient failingTransactions() {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems")) {
                        throw SdkClientException.create("storage down");
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static void put(String table, Map<String, AttributeValue> item) {
        client.putItem(b -> b.tableName(table).item(item));
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }

    private static final class FixedKey implements EmailIndexKeyProvider {
        @Override
        public byte[] hmacKey() {
            return new byte[32];
        }

        @Override
        public String keyId() {
            return "k1";
        }
    }
}
