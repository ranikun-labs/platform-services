package com.ranikunlabs.platform.devaigrant;

/**
 * Reads one trusted String value by its fixed path. The production adapter is {@link SsmTrustedParameterSource}.
 * Tests replace it with a fake, so no test calls AWS.
 */
public interface TrustedParameterSource {

    /**
     * @return the parameter value as a String
     * @throws ParameterUnavailableException when the value cannot be read as a plain String. The caller then refuses
     *     the run with DENIED_CONFIG and calls nothing else.
     */
    String read(String path);
}
