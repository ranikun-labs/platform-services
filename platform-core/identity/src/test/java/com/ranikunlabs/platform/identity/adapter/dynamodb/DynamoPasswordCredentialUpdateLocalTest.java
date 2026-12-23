package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.PasswordCredentialUpdatePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.contract.PasswordCredentialUpdateContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.ranikunlabs.platform.identity.contract.PasswordCredentialUpdateContract.NEW;
import static com.ranikunlabs.platform.identity.contract.PasswordCredentialUpdateContract.OLD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 비밀번호 변경을 DynamoDB Local과 Identity 역할의 동작만으로 확인한다(RPL-559). 합성 데이터만 쓴다. */
class DynamoPasswordCredentialUpdateLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(4);
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;
    private static DynamoDbClient bounded;

    private final DynamoStore store = new DynamoStore();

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
        bounded = new IamBoundedDynamoDb(client).client();
        createTable(IDENTITY, "pk", "sk");
        createTable(STATUS, "accountId");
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

    @Test
    void 두_저장소_공통_시나리오를_통과한다() throws Exception {
        PasswordCredentialUpdateContract.verify(store);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INACTIVE", "SUSPENDED", "WITHDRAWN"})
    void 활성이_아닌_계정은_거절하고_아무것도_바꾸지_않는다(String status) {
        UUID account = store.activeAccount(OLD);
        setStatus(account, status);
        Map<String, AttributeValue> before = credential(account);

        assertThatThrownBy(() -> store.updater(ENCODER).updatePassword(account, NEW))
                .isInstanceOf(InvalidCredentialsException.class);
        assertThat(credential(account)).isEqualTo(before);
    }

    @Test
    void 상태_행이_없으면_없는_계정으로_거절한다() {
        UUID account = store.activeAccount(OLD);
        client.deleteItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(account.toString()))));
        Map<String, AttributeValue> before = credential(account);

        assertThatThrownBy(() -> store.updater(ENCODER).updatePassword(account, NEW))
                .isInstanceOf(IdentityAccountNotFoundException.class);
        assertThat(credential(account)).isEqualTo(before);
    }

    @Test
    void 읽은_뒤에_정지되면_새_비밀번호를_쓰지_않는다() {
        UUID account = store.activeAccount(OLD);
        Map<String, AttributeValue> before = credential(account);
        PasswordCredentialUpdatePort updater = store.updater(beforeWrite(() -> setStatus(account, "SUSPENDED")));

        assertThatThrownBy(() -> updater.updatePassword(account, NEW)).isInstanceOf(InvalidCredentialsException.class);
        assertThat(credential(account)).isEqualTo(before);
    }

    @Test
    void 버전을_올리지_않은_쓰기와_겹쳐도_덮어쓰지_않는다() {
        UUID account = store.activeAccount(OLD);
        String otherPassword = "Synthetic-Other-789";
        PasswordCredentialUpdatePort updater = store.updater(beforeWrite(() -> client.updateItem(b -> b.tableName(IDENTITY)
                .key(credentialKey(account)).updateExpression("SET passwordHash = :h")
                .expressionAttributeValues(Map.of(":h", s(ENCODER.encode(otherPassword)))))));

        assertThatThrownBy(() -> updater.updatePassword(account, NEW)).isInstanceOf(AccountStatusStoreException.class);
        assertThat(store.canLogIn(account, otherPassword)).isTrue();
    }

    @Test
    void 버전이_없는_행은_0으로_보고_1로_올린다() {
        UUID account = store.activeAccount(OLD);
        client.updateItem(b -> b.tableName(IDENTITY).key(credentialKey(account)).updateExpression("REMOVE credentialRevision"));

        store.updater(ENCODER).updatePassword(account, NEW);

        assertThat(store.revision(account)).isEqualTo(1);
        assertThat(store.canLogIn(account, NEW)).isTrue();
    }

    @Test
    void 저장_결과를_모르면_성공으로_답하지_않고_비밀번호와_해시를_드러내지_않는다() {
        UUID account = store.activeAccount(OLD);
        // 저장은 끝났지만 응답을 받지 못한 경우다.
        DynamoDbClient lostResponse = (DynamoDbClient) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DynamoDbClient.class}, (proxy, method, args) -> {
                    try {
                        Object result = method.invoke(bounded, args);
                        if ("transactWriteItems".equals(method.getName())) {
                            throw SdkClientException.create("response lost");
                        }
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        var adapter = new DynamoPasswordCredentialUpdateAdapter(lostResponse, IDENTITY, STATUS, ENCODER, 0);

        Throwable failure = catchThrowable(() -> adapter.updatePassword(account, NEW));

        assertThat(failure).isInstanceOf(AccountStatusStoreException.class);
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertThat(trace.toString()).doesNotContain(NEW, "$2a$", account.toString());
    }

    /** 자격증명을 읽은 뒤, 쓰기 전에 끼어드는 일을 만든다. */
    private static PasswordEncoder beforeWrite(Runnable action) {
        return new PasswordEncoder() {
            @Override
            public String encode(CharSequence raw) {
                action.run();
                return ENCODER.encode(raw);
            }

            @Override
            public boolean matches(CharSequence raw, String encoded) {
                return ENCODER.matches(raw, encoded);
            }
        };
    }

    private static final class DynamoStore implements PasswordCredentialUpdateContract.Store {

        private final DynamoTokenSessionAdapter sessions =
                new DynamoTokenSessionAdapter(bounded, IDENTITY, STATUS, Clock.systemUTC(), 1);
        private final DynamoCredentialAdapter credentials = new DynamoCredentialAdapter(
                bounded, IDENTITY, ENCODER, Clock.systemUTC(), 10, 900, new FixedKey());

        @Override
        public UUID activeAccount(String password) {
            UUID account = UUID.randomUUID();
            client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", s("LOGIN#" + login(account)), "sk", s("OWNER"),
                    "accountId", s(account.toString()))));
            Map<String, AttributeValue> row = new HashMap<>(credentialKey(account));
            row.putAll(Map.of("loginId", s(login(account)), "passwordHash", s(ENCODER.encode(password)),
                    "credentialRevision", AttributeValue.fromN("1")));
            client.putItem(b -> b.tableName(IDENTITY).item(row));
            setStatus(account, "ACTIVE");
            sessions.replaceForAccount(account, "session-" + account, OffsetDateTime.now().plusDays(1));
            return account;
        }

        @Override
        public PasswordCredentialUpdatePort updater(PasswordEncoder encoder) {
            return new DynamoPasswordCredentialUpdateAdapter(bounded, IDENTITY, STATUS, encoder, 5);
        }

        @Override
        public boolean canLogIn(UUID account, String password) {
            try {
                return credentials.authenticate(login(account), password).accountId().equals(account);
            } catch (InvalidCredentialsException refused) {
                return false;
            }
        }

        @Override
        public long revision(UUID account) {
            return Long.parseLong(credential(account).get("credentialRevision").n());
        }

        @Override
        public boolean sessionAlive(UUID account) {
            return sessions.findByToken("session-" + account).isPresent();
        }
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

    private static String login(UUID account) {
        return account + "@example.test";
    }

    private static void setStatus(UUID account, String status) {
        client.putItem(b -> b.tableName(STATUS).item(Map.of("accountId", s(account.toString()),
                "accountStatus", s(status), "version", AttributeValue.fromN("1"))));
    }

    private static Map<String, AttributeValue> credentialKey(UUID account) {
        return Map.of("pk", s("ACCT#" + account), "sk", s("CRED#PASSWORD"));
    }

    private static Map<String, AttributeValue> credential(UUID account) {
        return client.getItem(b -> b.tableName(IDENTITY).key(credentialKey(account)).consistentRead(true)).item();
    }

    private static void createTable(String name, String... keys) {
        client.createTable(b -> b.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(Arrays.stream(keys).map(k -> AttributeDefinition.builder()
                        .attributeName(k).attributeType(ScalarAttributeType.S).build()).toList())
                .keySchema(Arrays.stream(keys).map(k -> KeySchemaElement.builder()
                        .attributeName(k).keyType(k.equals(keys[0]) ? KeyType.HASH : KeyType.RANGE).build()).toList()));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }
}
