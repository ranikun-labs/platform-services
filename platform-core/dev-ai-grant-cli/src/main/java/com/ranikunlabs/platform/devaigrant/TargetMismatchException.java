package com.ranikunlabs.platform.devaigrant;

/**
 * The Aurora or DynamoDB target that the process is configured to use is not the trusted DEV target. The message
 * names the field that differs and never prints the configured value.
 */
public final class TargetMismatchException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public TargetMismatchException(String message) {
        super(message);
    }
}
