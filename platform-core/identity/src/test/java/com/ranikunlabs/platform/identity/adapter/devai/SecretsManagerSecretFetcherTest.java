package com.ranikunlabs.platform.identity.adapter.devai;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 모의 클라이언트만 쓴다. 실제 Secrets Manager 호출은 하지 않는다. 값은 시험이 무작위로 만든다. */
class SecretsManagerSecretFetcherTest {

    @Test
    void theClientIsNotCreatedOrCalledUntilTheFirstFetch() {
        AtomicInteger created = new AtomicInteger();
        SecretsManagerClient client = mock(SecretsManagerClient.class);
        SecretsManagerSecretFetcher fetcher = new SecretsManagerSecretFetcher(() -> {
            created.incrementAndGet();
            return client;
        });
        assertThat(created).hasValue(0);
        when(client.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString(java.util.Base64.getEncoder().encodeToString(new byte[40])).build());
        assertThat(fetcher.fetch("secret/id")).hasSize(40);
        fetcher.fetch("secret/id");
        assertThat(created).hasValue(1);
        verify(client, org.mockito.Mockito.times(2)).getSecretValue(any(GetSecretValueRequest.class));
    }

    @Test
    void binaryValuesAreReturnedAsBytesAndAnEmptySecretFails() {
        SecretsManagerClient client = mock(SecretsManagerClient.class);
        byte[] bytes = new byte[48];
        new java.security.SecureRandom().nextBytes(bytes);
        when(client.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(GetSecretValueResponse.builder().secretBinary(SdkBytes.fromByteArray(bytes)).build())
                .thenReturn(GetSecretValueResponse.builder().build());
        SecretsManagerSecretFetcher fetcher = new SecretsManagerSecretFetcher(() -> client);
        assertThat(fetcher.fetch("a")).isEqualTo(bytes);
        assertThatThrownBy(() -> fetcher.fetch("b")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sdkFailureBecomesAnErrorWithoutTheSecretNameInTheMessage() {
        SecretsManagerClient client = mock(SecretsManagerClient.class);
        when(client.getSecretValue(any(GetSecretValueRequest.class)))
                .thenThrow(AwsServiceException.builder().message("denied for secret/very-private").build());
        assertThatThrownBy(() -> new SecretsManagerSecretFetcher(() -> client).fetch("secret/very-private"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("very-private");
    }

    @Test
    void blankSecretIdIsRefused() {
        assertThatThrownBy(() -> new SecretsManagerSecretFetcher(() -> mock(SecretsManagerClient.class)).fetch(" "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stringValueMustBeBase64AndAtLeast32BytesElseFailClosed() {
        SecretsManagerClient client = mock(SecretsManagerClient.class);
        when(client.getSecretValue(any(GetSecretValueRequest.class)))
                .thenReturn(GetSecretValueResponse.builder().secretString("not base64 !!").build())
                .thenReturn(GetSecretValueResponse.builder().secretString(java.util.Base64.getEncoder().encodeToString(new byte[31])).build())
                .thenReturn(GetSecretValueResponse.builder().secretBinary(SdkBytes.fromByteArray(new byte[31])).build());
        SecretsManagerSecretFetcher fetcher = new SecretsManagerSecretFetcher(() -> client);
        assertThatThrownBy(() -> fetcher.fetch("a")).isInstanceOf(IllegalStateException.class).hasMessageNotContaining("base64 !!");
        assertThatThrownBy(() -> fetcher.fetch("b")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fetcher.fetch("c")).isInstanceOf(IllegalStateException.class);
    }
}
