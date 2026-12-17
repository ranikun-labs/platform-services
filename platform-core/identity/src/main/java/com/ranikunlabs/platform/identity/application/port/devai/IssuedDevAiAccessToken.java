package com.ranikunlabs.platform.identity.application.port.devai;

import java.time.Instant;

/** 발급된 Access JWT. 값은 비밀이므로 toString에 싣지 않는다. */
public record IssuedDevAiAccessToken(String value, Instant expiresAt) {

    @Override
    public String toString() {
        return "IssuedDevAiAccessToken[value=<redacted>, expiresAt=" + expiresAt + "]";
    }
}
