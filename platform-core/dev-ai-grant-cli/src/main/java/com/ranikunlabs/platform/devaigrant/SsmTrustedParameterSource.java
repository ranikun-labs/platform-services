package com.ranikunlabs.platform.devaigrant;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Reads the trusted DEV target from SSM Parameter Store (RPL-447).
 *
 * <ul>
 *   <li>The region is fixed to {@link #FIXED_REGION}. This repository's AWS CI and RDS trust bundle use only
 *       ap-northeast-2, so the region is a code constant and not a setting.</li>
 *   <li>Any SSM or AWS endpoint override, and any region override in the environment or system properties, is
 *       refused before the SSM client is built. The SDK would otherwise send the trusted read to a host that the
 *       operator chose.</li>
 *   <li>Values are read with {@code withDecryption=false} and must be of type {@code String}. The read never
 *       returns the value to a log.</li>
 * </ul>
 *
 * <p>The SSM client is built on the first read, so a refused run never creates it.
 */
public final class SsmTrustedParameterSource implements TrustedParameterSource, AutoCloseable {

    /** The only region the CLI reads SSM from. */
    public static final Region FIXED_REGION = Region.AP_NORTHEAST_2;

    private final Map<String, String> env;
    private final Map<String, String> systemProperties;
    private final Function<Region, SsmClient> clientFactory;
    private SsmClient client;

    /**
     * @param env the process environment. Only the names of override keys are checked, never their values.
     * @param systemProperties the JVM system properties, as strings
     * @param clientFactory builds the SSM client for {@link #FIXED_REGION}. Tests pass a mock.
     */
    public SsmTrustedParameterSource(
            Map<String, String> env,
            Map<String, String> systemProperties,
            Function<Region, SsmClient> clientFactory
    ) {
        this.env = Objects.requireNonNull(env);
        this.systemProperties = Objects.requireNonNull(systemProperties);
        this.clientFactory = Objects.requireNonNull(clientFactory);
    }

    @Override
    public String read(String path) {
        Optional<String> override = findOverride(env, systemProperties);
        if (override.isPresent()) {
            throw new ParameterUnavailableException(
                    "SSM 엔드포인트 또는 리전 재지정(" + override.get() + ")이 있어 거부합니다.");
        }
        GetParameterResponse response;
        try {
            response = client().getParameter(GetParameterRequest.builder()
                    .name(path)
                    .withDecryption(false)
                    .build());
        } catch (RuntimeException failure) {
            throw new ParameterUnavailableException("SSM 값(" + path + ")을 읽지 못해 거부합니다.");
        }
        if (response == null || response.parameter() == null
                || response.parameter().type() != ParameterType.STRING) {
            throw new ParameterUnavailableException("SSM 값(" + path + ")이 String이 아니라서 거부합니다.");
        }
        return response.parameter().value();
    }

    private SsmClient client() {
        if (client == null) {
            client = clientFactory.apply(FIXED_REGION);
        }
        return client;
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
        }
    }

    /**
     * @return the first endpoint or region override key that is set, or empty. Only the key name is returned.
     */
    static Optional<String> findOverride(Map<String, String> env, Map<String, String> systemProperties) {
        for (String key : env.keySet()) {
            if (key.startsWith("AWS_ENDPOINT_URL") || "AWS_REGION".equals(key) || "AWS_DEFAULT_REGION".equals(key)) {
                return Optional.of(key);
            }
        }
        for (String key : systemProperties.keySet()) {
            String lower = key.toLowerCase(Locale.ROOT);
            if (lower.startsWith("aws.") && (lower.contains("endpoint") || lower.contains("region"))) {
                return Optional.of(key);
            }
        }
        return Optional.empty();
    }
}
