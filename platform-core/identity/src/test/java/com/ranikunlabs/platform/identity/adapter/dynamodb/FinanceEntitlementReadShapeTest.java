package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityFinanceEntitlement;
import com.ranikunlabs.platform.identity.migration.IdentityItemConverter;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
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

import java.net.ServerSocket;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-565 G-7: 이관이 쓴 Finance 자격 항목을 회원 서비스의 실제 읽기 어댑터({@link DynamoFinanceEnrollmentAdapter})가 읽는지 확인한다.
 * 로컬 DynamoDB(인메모리)만 쓴다. 실제 테이블과 AWS는 쓰지 않는다.
 */
class FinanceEntitlementReadShapeTest {

    private static final String IDENTITY = "identity-shape-test";
    private static final UUID ANN = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final EmailIndexKeyer KEYER = keyer();
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private static EmailIndexKeyer keyer() {
        EmailIndexKeyProvider provider = new EmailIndexKeyProvider() {
            @Override
            public String keyId() {
                return "synthetic-key-1";
            }

            @Override
            public byte[] hmacKey() {
                byte[] key = new byte[32];
                java.util.Arrays.fill(key, (byte) 0x11);
                return key;
            }
        };
        return new HmacEmailIndexKeyer(provider);
    }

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
                .attributeDefinitions(attr("pk"), attr("sk"))
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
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

    private static AttributeDefinition attr(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static AttributeValue toAttribute(Object value) {
        if (value instanceof String text) {
            return AttributeValue.fromS(text);
        }
        if (value instanceof Long number) {
            return AttributeValue.fromN(Long.toString(number));
        }
        if (value instanceof Boolean flag) {
            return AttributeValue.fromBool(flag);
        }
        throw new IllegalArgumentException("unexpected attribute type in fixture");
    }

    /** 변환기가 만든 항목을 DynamoDB 항목으로 쓴다(이관 도구의 쓰기 모양과 같다: 속성 이름·타입 그대로). */
    private static void writeIdentityItems(ConversionResult result) {
        for (MigratedItem item : result.items()) {
            if (item.table() != Table.IDENTITY) {
                continue;
            }
            Map<String, AttributeValue> row = new HashMap<>();
            row.put("pk", AttributeValue.fromS(item.pk()));
            row.put("sk", AttributeValue.fromS(item.sk()));
            item.attributes().forEach((name, value) -> row.put(name, toAttribute(value)));
            client.putItem(b -> b.tableName(IDENTITY).item(row));
        }
    }

    private static boolean readerSeesEntitlement(UUID id, String state) {
        Snapshot source = new Snapshot(
                java.util.List.of(new AccountRow(id, "ACTIVE", "ann@example.test", 1_700_000_100_000_000L,
                        1_700_000_100_000_000L, 0L, null)),
                java.util.List.of(new CredentialRow(id, "ann-login-" + state.toLowerCase(), "$2a$SYNTHETIC-HASH-ANN", 0L)),
                java.util.List.of(new ExternalRow(id, IdentityFinanceEntitlement.PROVIDER, id.toString(), 1_700_000_300_500_000L)));
        IdentityFinanceEntitlement.RevocationList list = "GRANTED".equals(state)
                ? IdentityFinanceEntitlement.RevocationList.complete(Map.of())
                : IdentityFinanceEntitlement.RevocationList.complete(Map.of(id, 1_700_000_400L));
        IdentityItemConverter converter = new IdentityItemConverter(KEYER, () -> list);
        ConversionResult result = converter.convert(source);
        assertThat(result.issues()).isEmpty();
        writeIdentityItems(result);
        return new DynamoFinanceEnrollmentAdapter(client, IDENTITY).isFinanceEnrolled(id);
    }

    @Test
    void 읽기_어댑터의_항목_키가_이관_규칙의_키와_같다() {
        assertThat(DynamoFinanceEnrollmentAdapter.ENTITLEMENT_SK).isEqualTo(IdentityFinanceEntitlement.SK);
    }

    @Test
    void 회수_아님으로_옮긴_자격은_회원_서비스_읽기에서_참이다() {
        assertThat(readerSeesEntitlement(ANN, "GRANTED")).isTrue();
    }

    @Test
    void 회수됨으로_옮긴_자격은_회원_서비스_읽기에서_거짓이다() {
        UUID bob = UUID.fromString("22222222-2222-4222-8222-222222222222");
        assertThat(readerSeesEntitlement(bob, "REVOKED")).isFalse();
    }
}
