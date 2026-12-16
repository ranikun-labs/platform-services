package com.ranikunlabs.platform.devaigrant;

/**
 * A trusted value could not be read, is missing or blank, or is refused by the endpoint and region guard. The message
 * names the parameter path or the override key, and never the value.
 */
public final class ParameterUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ParameterUnavailableException(String message) {
        super(message);
    }
}
