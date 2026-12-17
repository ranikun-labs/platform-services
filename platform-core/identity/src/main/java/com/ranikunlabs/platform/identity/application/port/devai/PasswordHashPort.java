package com.ranikunlabs.platform.identity.application.port.devai;

/** 비밀번호 해시 포트. 원문 비밀번호는 이 포트 밖으로 나가지 않는다. */
public interface PasswordHashPort {

    String hash(String rawPassword);
}
