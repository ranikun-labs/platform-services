package com.ranikunlabs.platform.identity.adapter.dynamodb;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamoAccountProfileMapperTest {

    private final DynamoAccountProfileMapper mapper = new DynamoAccountProfileMapper();
    private final DynamoAccountProfileMapper.AccountProfile profile = new DynamoAccountProfileMapper.AccountProfile(
            "0f8fad5b-d9cb-469f-a165-70867728950e", "user@example.com", Instant.parse("2026-12-17T00:00:00Z"));

    @Test
    void roundTripsTheProfileItemWithFixedKeysAndSupportedVersion() {
        Map<String, AttributeValue> item = mapper.toItem(profile);

        assertThat(item.get("pk").s()).isEqualTo("ACCT#0f8fad5b-d9cb-469f-a165-70867728950e");
        assertThat(item.get("sk").s()).isEqualTo("PROFILE");
        assertThat(item.get("schemaVersion").n()).isEqualTo("1");
        assertThat(mapper.fromItem(item)).isEqualTo(profile);
    }

    @Test
    void itemCarriesOnlyNonSecretAttributes() {
        assertThat(mapper.toItem(profile).keySet())
                .containsExactlyInAnyOrder("pk", "sk", "primaryEmail", "createdAt", "schemaVersion");
    }

    @Test
    void rejectsAnUnknownSchemaVersionInsteadOfGuessingTheLayout() {
        for (String unknown : new String[] {"0", "2", "99", "-1"}) {
            Map<String, AttributeValue> item = withSchemaVersion(AttributeValue.builder().n(unknown).build());
            assertThatThrownBy(() -> mapper.fromItem(item))
                    .as("schemaVersion=%s", unknown)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("unsupported account profile schemaVersion");
        }
    }

    @Test
    void rejectsAMissingOrNonNumericSchemaVersion() {
        Map<String, AttributeValue> missing = mapper.toItem(profile);
        Map<String, AttributeValue> withoutVersion = new HashMap<>(missing);
        withoutVersion.remove("schemaVersion");
        assertThatThrownBy(() -> mapper.fromItem(withoutVersion))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> mapper.fromItem(withSchemaVersion(AttributeValue.builder().s("1").build())))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mapper.fromItem(withSchemaVersion(AttributeValue.builder().n("1.5").build())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-integer");
    }

    @Test
    void rejectsAWrongKeyShape() {
        Map<String, AttributeValue> wrongSortKey = new HashMap<>(mapper.toItem(profile));
        wrongSortKey.put("sk", AttributeValue.builder().s("CRED#PASSWORD").build());
        assertThatThrownBy(() -> mapper.fromItem(wrongSortKey)).isInstanceOf(IllegalStateException.class);

        Map<String, AttributeValue> wrongPartitionKey = new HashMap<>(mapper.toItem(profile));
        wrongPartitionKey.put("pk", AttributeValue.builder().s("EMAIL#user@example.com").build());
        assertThatThrownBy(() -> mapper.fromItem(wrongPartitionKey)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsBlankRequiredFieldsInTheDomainRecord() {
        assertThatThrownBy(() -> new DynamoAccountProfileMapper.AccountProfile(" ", "u@example.com", Instant.EPOCH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DynamoAccountProfileMapper.AccountProfile(
                "0f8fad5b-d9cb-469f-a165-70867728950e", "", Instant.EPOCH))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsANonUuidAccountIdOnWriteAndRead() {
        for (String bad : new String[] {"acc-1", "a#b", "ACCT#0f8fad5b-d9cb-469f-a165-70867728950e", "1-1-1-1-1"}) {
            assertThatThrownBy(() -> new DynamoAccountProfileMapper.AccountProfile(
                    bad, "u@example.com", Instant.EPOCH))
                    .as("write %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // A stored item whose partition key carries an extra delimiter must fail closed on read.
        Map<String, AttributeValue> item = new HashMap<>(mapper.toItem(profile));
        item.put("pk", AttributeValue.builder().s("ACCT#0f8fad5b-d9cb-469f-a165-70867728950e#x").build());
        assertThatThrownBy(() -> mapper.fromItem(item)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void writesCreatedAtAsEpochSecondsNumberNotIsoString() {
        Map<String, AttributeValue> item = mapper.toItem(profile);

        assertThat(item.get("createdAt").n()).isEqualTo("1797465600");
        assertThat(item.get("createdAt").s()).isNull();
    }

    @Test
    void isoStringCreatedAtFailsClosedAsAnIllegalStateException() {
        Map<String, AttributeValue> item = new HashMap<>(mapper.toItem(profile));
        item.put("createdAt", AttributeValue.builder().s("2026-12-17T00:00:00Z").build());
        assertThatThrownBy(() -> mapper.fromItem(item))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("createdAt");
    }

    private Map<String, AttributeValue> withSchemaVersion(AttributeValue version) {
        Map<String, AttributeValue> item = new HashMap<>(mapper.toItem(profile));
        item.put("schemaVersion", version);
        return item;
    }
}
