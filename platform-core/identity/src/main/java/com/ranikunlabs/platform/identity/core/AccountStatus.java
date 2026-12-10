package com.ranikunlabs.platform.identity.core;

/**
 * Lifecycle state of a platform account.
 *
 * <p>{@code INACTIVE} is kept as-is; its mapping to a future state is an open owner decision (O-6).
 * {@code WITHDRAWN} is defined but has no transition path yet (contract §3.3, §3.9).
 */
public enum AccountStatus {
    ACTIVE,
    INACTIVE,
    SUSPENDED,
    WITHDRAWN
}
