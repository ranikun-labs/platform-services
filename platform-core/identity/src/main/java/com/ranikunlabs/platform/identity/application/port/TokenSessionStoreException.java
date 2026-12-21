package com.ranikunlabs.platform.identity.application.port;

/**
 * The refresh-session store could not complete an operation (storage failure, transaction conflict beyond the retry
 * limit, or an unreadable row). Callers must treat the operation as not done and fail closed.
 */
public final class TokenSessionStoreException extends RuntimeException {

    public TokenSessionStoreException(String message) {
        super(message);
    }

    public TokenSessionStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
