package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Objects;

/** {@link PasswordHashPort}를 모듈의 단일 PasswordEncoder(BCrypt)로 구현한다. 인증 검증과 같은 인코더라 해시 형식이 맞는다. */
public final class BcryptPasswordHashAdapter implements PasswordHashPort {

    private final PasswordEncoder encoder;

    public BcryptPasswordHashAdapter(PasswordEncoder encoder) {
        this.encoder = Objects.requireNonNull(encoder);
    }

    @Override
    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }
}
