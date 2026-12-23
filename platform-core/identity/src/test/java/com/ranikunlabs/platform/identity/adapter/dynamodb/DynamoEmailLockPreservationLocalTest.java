package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.ConfirmResult;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.core.Product;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 규칙: 이메일 잠금 행에 이 코드가 모르는 속성이 있어도 인증 확인은 그 속성을 남기고, 인증이 끝난 행은 어떤 가입도
 * 덮어쓰지 않는다(RPL-559). 실제 엔진(DynamoDB Local)으로 확인한다.
 */
class DynamoEmailLockPreservationLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final long NOW = 1_800_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final EmailIndexKeyer KEYER = EmailIndexKeyer.PLAINTEXT_LEGACY;
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private final UUID owner = UUID.randomUUID();
    private final String email = "person-" + UUID.randomUUID() + "@gmail.com";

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

    @Test
    void verificationAddsOnlyTheVerifiedTimeAndKeepsUnknownAttributes() {
        Map<String, AttributeValue> expected = putLock(Map.of("pendingExpiresAt", n(NOW + 1_000)));
        put(IDENTITY, Map.of("pk", s("ACCT#" + owner), "sk", s("PROFILE"), "primaryEmail", s(email)));
        put(IDENTITY, Map.of("pk", s("ACCT#" + owner), "sk", s("EMAILCODE"), "codeHash", s("code-hash"),
                "issuedAt", n(NOW), "expiresAt", n(NOW + 600), "attempts", n(1)));
        put(STATUS, Map.of("accountId", s(owner.toString()), "accountStatus", s("INACTIVE"), "version", n(1)));

        assertThat(new DynamoEmailVerificationAdapter(client, IDENTITY, STATUS, CLOCK, KEYER)
                .confirm(owner, "code-hash", 3)).isEqualTo(ConfirmResult.CONFIRMED);

        expected.put("verifiedAt", n(NOW));
        assertThat(lock()).isEqualTo(expected);
    }

    /** 만료 시각이 지난 채 남아 있어도 인증된 행이면 넘겨받지 못한다. */
    @Test
    void emailSignupNeverOverwritesAVerifiedLock() {
        Map<String, AttributeValue> lock = putLock(Map.of("verifiedAt", n(NOW - 10), "pendingExpiresAt", n(NOW - 1)));
        UUID candidate = UUID.randomUUID();

        assertThat(new DynamoAccountRegistrationAdapter(client, IDENTITY, STATUS, CLOCK, Duration.ofHours(24), 0, KEYER)
                .register(new NewPasswordAccount(candidate, email, "login-" + candidate, "$2a$10$hash",
                        new TermsConsent(Product.DEV_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, true, null, NOW))))
                .isInstanceOf(AccountRegistrationPort.DuplicateEmail.class);

        assertThat(lock()).isEqualTo(lock);
        assertNoAccount(candidate);
    }

    @Test
    void googleSignupNeverOverwritesAVerifiedLock() {
        Map<String, AttributeValue> lock = putLock(Map.of("verifiedAt", n(NOW - 10), "pendingExpiresAt", n(NOW - 1)));
        UUID candidate = UUID.randomUUID();

        DynamoGoogleAccountAdapter google = new DynamoGoogleAccountAdapter(client, IDENTITY, STATUS, CLOCK, KEYER, 0, true);
        assertThat(google.resolve("sub-" + candidate, email, true)).isInstanceOf(GoogleAccountPort.EmailInUse.class);
        assertThat(GoogleSignups.confirm(client, IDENTITY, STATUS, google, "sub-" + candidate, email, candidate, NOW))
                .isInstanceOf(GoogleAccountPort.EmailInUse.class);

        assertThat(lock()).isEqualTo(lock);
        assertNoAccount(candidate);
    }

    /** 가입이 미인증 잠금을 읽은 뒤, 쓰기 직전에 원래 소유자의 인증이 끝난 순서. 쓰기 조건이 막아야 한다. */
    @Test
    void googleSignupDoesNotOverwriteALockVerifiedAfterItWasRead() {
        putLock(Map.of("pendingExpiresAt", n(NOW - 1)));
        put(STATUS, Map.of("accountId", s(owner.toString()), "accountStatus", s("INACTIVE"), "version", n(1)));
        UUID candidate = UUID.randomUUID();
        AtomicReference<Map<String, AttributeValue>> verified = new AtomicReference<>();
        DynamoDbClient verifyBeforeWrite = beforeTransact(() -> {
            if (verified.get() == null) {
                verified.set(putLock(Map.of("pendingExpiresAt", n(NOW - 1), "verifiedAt", n(NOW))));
            }
        });

        DynamoGoogleAccountAdapter google = new DynamoGoogleAccountAdapter(verifyBeforeWrite, IDENTITY, STATUS, CLOCK, KEYER, 0, true);
        assertThat(google.resolve("sub-" + candidate, email, true)).isInstanceOf(GoogleAccountPort.SignupEligible.class);
        assertThat(GoogleSignups.confirm(client, IDENTITY, STATUS, google, "sub-" + candidate, email, candidate, NOW))
                .isInstanceOf(GoogleAccountPort.EmailInUse.class);

        assertThat(verified.get()).isNotNull();
        assertThat(lock()).isEqualTo(verified.get());
        assertNoAccount(candidate);
    }

    private static DynamoDbClient beforeTransact(Runnable action) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems")) {
                        action.run();
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private Map<String, AttributeValue> putLock(Map<String, AttributeValue> state) {
        Map<String, AttributeValue> lock = new HashMap<>(Map.of("pk", s("EMAIL#" + KEYER.indexKey(email)),
                "sk", s("OWNER"), "accountId", s(owner.toString()), "schemaVersion", n(1),
                "futureAttribute", s("kept"), "futureTime", n(NOW - 5)));
        lock.putAll(state);
        put(IDENTITY, lock);
        return lock;
    }

    private Map<String, AttributeValue> lock() {
        return client.getItem(b -> b.tableName(IDENTITY).consistentRead(true)
                .key(Map.of("pk", s("EMAIL#" + KEYER.indexKey(email)), "sk", s("OWNER")))).item();
    }

    private static void assertNoAccount(UUID candidate) {
        assertThat(client.getItem(b -> b.tableName(STATUS).consistentRead(true)
                .key(Map.of("accountId", s(candidate.toString())))).item()).isEmpty();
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
}
