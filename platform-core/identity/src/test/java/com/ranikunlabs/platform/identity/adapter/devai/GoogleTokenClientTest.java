package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleExchangeException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GoogleTokenClientTest {

    private MockWebServer server;

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    private GoogleTokenClient client() {
        return new GoogleTokenClient("client-x", () -> "secret-value", server.url("/token").uri(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    }

    private static String jwt(String payloadJson) {
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void exchangeSendsPkceFormAndParsesIdTokenClaims() throws Exception {
        String payload = "{\"iss\":\"https://accounts.google.com\",\"sub\":\"12345\",\"aud\":\"client-x\","
                + "\"nonce\":\"n1\",\"email\":\"a@example.test\",\"email_verified\":true,\"exp\":2000000000,\"iat\":1999999000}";
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"id_token\":\"" + jwt(payload) + "\",\"token_type\":\"Bearer\"}"));

        GoogleIdToken token = client().exchange("auth-code", "verifier-1", "https://cb.example.test/cb");

        RecordedRequest request = server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        String body = request.getBody().readUtf8();
        assertThat(body).contains("code=auth-code", "code_verifier=verifier-1", "client_secret=secret-value",
                "grant_type=authorization_code");
        assertThat(token.sub()).isEqualTo("12345");
        assertThat(token.aud()).isEqualTo("client-x");
        assertThat(token.nonce()).isEqualTo("n1");
        assertThat(token.emailVerified()).isTrue();
        assertThat(token.exp()).isEqualTo(2000000000L);
    }

    @Test
    void nonOkResponseIsExchangeFailure() {
        server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"invalid_grant\"}"));
        assertThatThrownBy(() -> client().exchange("bad", "v", "https://cb.example.test/cb"))
                .isInstanceOf(GoogleExchangeException.class);
    }

    @Test
    void nonBooleanEmailVerifiedBecomesNull() throws Exception {
        String payload = "{\"iss\":\"accounts.google.com\",\"sub\":\"1\",\"aud\":\"client-x\",\"nonce\":\"n\","
                + "\"email\":\"a@example.test\",\"email_verified\":\"true\",\"exp\":1,\"iat\":1}";
        server.enqueue(new MockResponse().setBody("{\"id_token\":\"" + jwt(payload) + "\"}"));
        GoogleIdToken token = client().exchange("c", "v", "https://cb.example.test/cb");
        assertThat(token.emailVerified()).isNull();
    }
}
