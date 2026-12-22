package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Supplier;
import java.net.URLEncoder;

/**
 * {@link GoogleTokenExchangePort}의 HTTP 구현(RPL-557). JDK HttpClient와 짧은 타임아웃만 쓴다(추가 의존성 없음).
 * token endpoint 응답은 TLS로 직접 받으므로 id_token payload를 서명 검증 없이 읽는다. 검사는 애플리케이션이 한다.
 * client secret은 처음 사용할 때 한 번 가져와 메모리에만 둔다. 로그·예외 메시지에 싣지 않는다.
 */
public final class GoogleTokenClient implements GoogleTokenExchangePort {

    public static final URI DEFAULT_TOKEN_ENDPOINT = URI.create("https://oauth2.googleapis.com/token");
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final URI endpoint;
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();
    private final String clientId;
    private final Supplier<String> clientSecret;
    private volatile String cachedSecret;

    public GoogleTokenClient(String clientId, Supplier<String> clientSecret, URI endpoint, HttpClient http) {
        this.clientId = Objects.requireNonNull(clientId);
        this.clientSecret = Objects.requireNonNull(clientSecret);
        this.endpoint = Objects.requireNonNull(endpoint);
        this.http = Objects.requireNonNull(http);
    }

    public static GoogleTokenClient create(String clientId, Supplier<String> clientSecret) {
        return new GoogleTokenClient(clientId, clientSecret, DEFAULT_TOKEN_ENDPOINT,
                HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    }

    @Override
    public GoogleIdToken exchange(String code, String codeVerifier, String redirectUri) {
        String body = form(
                "code", code,
                "code_verifier", codeVerifier,
                "client_id", clientId,
                "client_secret", secret(),
                "redirect_uri", redirectUri,
                "grant_type", "authorization_code");
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException failure) {
            throw new GoogleExchangeException("google token endpoint unreachable", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GoogleExchangeException("google token exchange interrupted", interrupted);
        }
        if (response.statusCode() != 200) {
            throw new GoogleExchangeException("google token endpoint rejected the exchange", null);
        }
        try {
            JsonNode root = json.readTree(response.body());
            String idToken = text(root, "id_token");
            if (idToken == null) {
                throw new GoogleExchangeException("google token response has no id_token", null);
            }
            return parseIdToken(idToken);
        } catch (GoogleExchangeException known) {
            throw known;
        } catch (RuntimeException malformed) {
            throw new GoogleExchangeException("google token response is malformed", malformed);
        }
    }

    private GoogleIdToken parseIdToken(String idToken) {
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) {
            throw new GoogleExchangeException("id_token shape is invalid", null);
        }
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        JsonNode claims = json.readTree(payload);
        JsonNode verified = claims.get("email_verified");
        return new GoogleIdToken(
                text(claims, "iss"), text(claims, "sub"), text(claims, "aud"), text(claims, "azp"),
                text(claims, "nonce"), text(claims, "email"),
                verified != null && verified.isBoolean() ? verified.booleanValue() : null,
                number(claims, "exp"), number(claims, "iat"),
                text(claims, "hd"), authTime(claims.get("auth_time")));
    }

    private String secret() {
        String value = cachedSecret;
        if (value == null) {
            value = clientSecret.get();
            if (value == null || value.isBlank()) {
                throw new GoogleExchangeException("google client secret is not available", null);
            }
            cachedSecret = value;
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isString() ? null : value.asString();
    }

    private static Long authTime(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToLong() ? (Long) value.longValue() : null;
    }

    private static Long number(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isNumber() ? null : value.asLong();
    }

    private static String form(String... pairs) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (i > 0) {
                out.append('&');
            }
            out.append(URLEncoder.encode(pairs[i], StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(pairs[i + 1] == null ? "" : pairs[i + 1], StandardCharsets.UTF_8));
        }
        return out.toString();
    }
}
