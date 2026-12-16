package com.ranikunlabs.platform.identity.application.port.handoff;

/**
 * The consent confirmation token store (Identity Redis) could not be read or written. Issuance and consumption
 * both treat this as fail-closed: no token is handed out and no handoff is created (RPL-447).
 */
public class ConsentConfirmTokenStoreUnavailableException extends RuntimeException {

    public ConsentConfirmTokenStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
