package com.ranikunlabs.platform.identity.core;

/**
 * Lifecycle state of a platform account.
 *
 * <p>{@code INACTIVE} is kept as-is; its mapping to a future state is an open owner decision (O-6).
 * {@code WITHDRAWN} is terminal. Only the operator withdraw command for DynamoDB Dev AI accounts writes it
 * (contract §3.9, appendix N).
 */
public enum AccountStatus {
    ACTIVE,
    INACTIVE,
    SUSPENDED,
    WITHDRAWN
}
