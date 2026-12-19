package com.ranikunlabs.platform.identity.adapter.dynamodb;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Maps the non-secret account profile item ({@code pk = ACCT#<accountId>}, {@code sk = PROFILE}) between the
 * domain record and DynamoDB attributes. It lives inside the adapter boundary, so no SDK type leaks upward.
 *
 * <p>Only non-secret attributes are mapped. Credential attributes (password hash, login ID) belong to other
 * items and are never read or written here.
 *
 * <p>Fail-closed: a missing key attribute, a wrong key shape, or any {@code schemaVersion} other than the
 * supported value throws. An unknown version is never guessed at or partially read.
 */
public final class DynamoAccountProfileMapper {

    /** The only item layout this mapper understands. Any other value is rejected. */
    static final int SUPPORTED_SCHEMA_VERSION = 1;

    private static final String PK = "pk";
    private static final String SK = "sk";
    private static final String PRIMARY_EMAIL = "primaryEmail";
    private static final String CREATED_AT = "createdAt";
    private static final String SCHEMA_VERSION = "schemaVersion";
    private static final String PK_PREFIX = "ACCT#";
    private static final String PROFILE_SK = "PROFILE";
    /** accountId is a canonical UUID. Rejecting everything else keeps '#' and other key delimiters out of pk. */
    private static final Pattern ACCOUNT_ID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    public record AccountProfile(String accountId, String primaryEmail, Instant createdAt) {

        public AccountProfile {
            requireText(accountId, "accountId");
            if (!ACCOUNT_ID.matcher(accountId).matches()) {
                throw new IllegalArgumentException("accountId must be a canonical UUID");
            }
            requireText(primaryEmail, "primaryEmail");
            Objects.requireNonNull(createdAt, "createdAt");
        }

        private static void requireText(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(name + " must not be blank");
            }
        }
    }

    public Map<String, AttributeValue> toItem(AccountProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return Map.of(
                PK, AttributeValue.builder().s(PK_PREFIX + profile.accountId()).build(),
                SK, AttributeValue.builder().s(PROFILE_SK).build(),
                PRIMARY_EMAIL, AttributeValue.builder().s(profile.primaryEmail()).build(),
                CREATED_AT, AttributeValue.builder().n(Long.toString(profile.createdAt().getEpochSecond())).build(),
                SCHEMA_VERSION, AttributeValue.builder().n(Integer.toString(SUPPORTED_SCHEMA_VERSION)).build());
    }

    public AccountProfile fromItem(Map<String, AttributeValue> item) {
        Objects.requireNonNull(item, "item");
        String pk = requiredString(item, PK);
        if (!pk.startsWith(PK_PREFIX) || pk.length() == PK_PREFIX.length()) {
            throw new IllegalStateException("account profile item has an unexpected partition key");
        }
        if (!PROFILE_SK.equals(requiredString(item, SK))) {
            throw new IllegalStateException("account profile item has an unexpected sort key");
        }
        requireSupportedSchemaVersion(item);
        Instant createdAt = Instant.ofEpochSecond(requiredNumber(item, CREATED_AT));
        try {
            return new AccountProfile(
                    pk.substring(PK_PREFIX.length()),
                    requiredString(item, PRIMARY_EMAIL),
                    createdAt);
        } catch (IllegalArgumentException invalid) {
            // Stored data is untrusted input here, so a violated domain rule is a fail-closed read error.
            throw new IllegalStateException("account profile item violates a domain rule", invalid);
        }
    }

    private static void requireSupportedSchemaVersion(Map<String, AttributeValue> item) {
        AttributeValue value = item.get(SCHEMA_VERSION);
        if (value == null || value.n() == null) {
            throw new IllegalStateException("account profile item is missing a numeric schemaVersion");
        }
        int version;
        try {
            version = Integer.parseInt(value.n());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("account profile item has a non-integer schemaVersion", e);
        }
        if (version != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalStateException("unsupported account profile schemaVersion: " + version);
        }
    }

    /** createdAt is epoch seconds (Number), the same layout as every other write path in this table (O-14). */
    private static long requiredNumber(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.n() == null) {
            throw new IllegalStateException("account profile item is missing numeric attribute " + name);
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("account profile item has a non-integer " + name, e);
        }
    }

    private static String requiredString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw new IllegalStateException("account profile item is missing string attribute " + name);
        }
        return value.s();
    }
}
