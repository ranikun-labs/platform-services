package com.ranikunlabs.platform.devaigrant;

import java.util.Optional;

/**
 * Which identity store the grant writes to. It is the same choice as {@code platform.identity.store} in the service.
 *
 * <ul>
 *   <li>{@link #JPA}: Aurora ledger plus DynamoDB copy (the original path). Used when the environment variable is unset.</li>
 *   <li>{@link #DYNAMODB}: the DynamoDB account row is the only ledger. No Aurora connection is made.</li>
 * </ul>
 *
 * <p>Any other value is refused before SSM is read, so a typo never falls back to the Aurora path.
 */
public enum StoreMode {
    JPA("jpa"),
    DYNAMODB("dynamodb");

    /** The environment variable that selects the mode. Same name as the service property, in environment form. */
    public static final String ENV_IDENTITY_STORE = "PLATFORM_IDENTITY_STORE";

    private final String value;

    StoreMode(String value) {
        this.value = value;
    }

    /** The exact property value ({@code jpa} or {@code dynamodb}). */
    public String value() {
        return value;
    }

    /**
     * @param raw the environment value; {@code null} means unset (JPA, the original behavior)
     * @return the mode, or empty when the value is anything else (fail-closed)
     */
    public static Optional<StoreMode> fromEnvironment(String raw) {
        if (raw == null) {
            return Optional.of(JPA);
        }
        for (StoreMode mode : values()) {
            if (mode.value.equals(raw)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
