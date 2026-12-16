package com.ranikunlabs.platform.devaigrant;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The SSM adapter with a mocked SSM client. No test calls AWS. */
class SsmTrustedParameterSourceTest {

    private static final String PATH = TrustedDevTarget.PATH_ACCOUNT_ID;

    private static GetParameterResponse response(String name, ParameterType type, String value) {
        return GetParameterResponse.builder()
                .parameter(Parameter.builder().name(name).type(type).value(value).build())
                .build();
    }

    /** A factory that counts how many clients were built, so a refused run can prove none was built. */
    private static Function<Region, SsmClient> factory(SsmClient client, AtomicInteger builds) {
        return region -> {
            builds.incrementAndGet();
            return client;
        };
    }

    @Test
    void readsEachFixedPathAsPlainStringWithoutDecryptionAndUsesTheFixedRegion() {
        SsmClient client = mock(SsmClient.class);
        when(client.getParameter(any(GetParameterRequest.class)))
                .thenReturn(response(PATH, ParameterType.STRING, "123456789012"));
        AtomicInteger builds = new AtomicInteger();

        try (SsmTrustedParameterSource source =
                     new SsmTrustedParameterSource(Map.of(), Map.of(), factory(client, builds))) {
            assertThat(source.read(PATH)).isEqualTo("123456789012");
        }

        ArgumentCaptor<GetParameterRequest> request = ArgumentCaptor.forClass(GetParameterRequest.class);
        verify(client).getParameter(request.capture());
        assertThat(request.getValue().name()).isEqualTo(PATH);
        assertThat(request.getValue().withDecryption()).isFalse();
        assertThat(builds.get()).isEqualTo(1);
        assertThat(SsmTrustedParameterSource.FIXED_REGION).isEqualTo(Region.AP_NORTHEAST_2);
    }

    @Test
    void getParameterFailureIsRefusedWithoutTheValueOrPath() {
        SsmClient client = mock(SsmClient.class);
        when(client.getParameter(any(GetParameterRequest.class))).thenThrow(SdkClientException.create("unreachable"));

        try (SsmTrustedParameterSource source =
                     new SsmTrustedParameterSource(Map.of(), Map.of(), factory(client, new AtomicInteger()))) {
            assertThatThrownBy(() -> source.read(PATH)).isInstanceOf(ParameterUnavailableException.class)
                    .hasMessageContaining("읽지 못해");
        }
    }

    @Test
    void nonStringParameterIsRefused() {
        // The contract says every value is a plain String. A SecureString or StringList is refused.
        SsmClient client = mock(SsmClient.class);
        when(client.getParameter(any(GetParameterRequest.class)))
                .thenReturn(response(PATH, ParameterType.SECURE_STRING, "encrypted"));

        try (SsmTrustedParameterSource source =
                     new SsmTrustedParameterSource(Map.of(), Map.of(), factory(client, new AtomicInteger()))) {
            assertThatThrownBy(() -> source.read(PATH)).isInstanceOf(ParameterUnavailableException.class)
                    .hasMessageContaining("String이 아니라서");
        }
    }

    @Test
    void endpointOverrideInEnvironmentIsRefusedBeforeAnyClientIsBuilt() {
        for (String key : new String[] {"AWS_ENDPOINT_URL", "AWS_ENDPOINT_URL_SSM"}) {
            AtomicInteger builds = new AtomicInteger();
            SsmClient client = mock(SsmClient.class);
            try (SsmTrustedParameterSource source = new SsmTrustedParameterSource(
                    Map.of(key, "https://example.invalid"), Map.of(), factory(client, builds))) {
                assertThatThrownBy(() -> source.read(PATH)).isInstanceOf(ParameterUnavailableException.class)
                        .hasMessageContaining("재지정");
            }
            assertThat(builds.get()).as(key).isZero();
        }
    }

    @Test
    void endpointOrRegionOverrideInSystemPropertiesIsRefusedBeforeAnyClientIsBuilt() {
        for (String key : new String[] {"aws.endpointUrl", "aws.endpointUrl.ssm", "aws.region"}) {
            AtomicInteger builds = new AtomicInteger();
            try (SsmTrustedParameterSource source = new SsmTrustedParameterSource(
                    Map.of(), Map.of(key, "x"), factory(mock(SsmClient.class), builds))) {
                assertThatThrownBy(() -> source.read(PATH)).isInstanceOf(ParameterUnavailableException.class);
            }
            assertThat(builds.get()).as(key).isZero();
        }
    }

    @Test
    void regionOverrideInEnvironmentIsRefused() {
        AtomicInteger builds = new AtomicInteger();
        try (SsmTrustedParameterSource source = new SsmTrustedParameterSource(
                Map.of("AWS_DEFAULT_REGION", "us-east-1"), Map.of(), factory(mock(SsmClient.class), builds))) {
            assertThatThrownBy(() -> source.read(PATH)).isInstanceOf(ParameterUnavailableException.class);
        }
        assertThat(builds.get()).isZero();
    }

    @Test
    void trustedValuesInEnvironmentOrSystemPropertiesAreIgnored() {
        // The value that SSM returns is the only value used. A same-named env or property cannot replace it.
        SsmClient client = mock(SsmClient.class);
        when(client.getParameter(any(GetParameterRequest.class)))
                .thenReturn(response(PATH, ParameterType.STRING, "123456789012"));
        Map<String, String> env = new HashMap<>();
        env.put(PATH, "999999999999");
        Map<String, String> props = new HashMap<>();
        props.put(PATH, "999999999999");

        try (SsmTrustedParameterSource source =
                     new SsmTrustedParameterSource(env, props, factory(client, new AtomicInteger()))) {
            assertThat(source.read(PATH)).isEqualTo("123456789012");
        }
    }

    @Test
    void awsProfileAndCredentialSettingsAreNotTreatedAsOverrides() {
        // Only endpoint and region overrides are refused. Credentials still come from the standard chain.
        SsmClient client = mock(SsmClient.class);
        when(client.getParameter(any(GetParameterRequest.class)))
                .thenReturn(response(PATH, ParameterType.STRING, "v"));
        try (SsmTrustedParameterSource source = new SsmTrustedParameterSource(
                Map.of("AWS_PROFILE", "operator"), Map.of(), factory(client, new AtomicInteger()))) {
            assertThat(source.read(PATH)).isEqualTo("v");
        }
    }
}
