package com.ranikunlabs.platform.documenthub.domain;

import java.util.Objects;
import java.util.UUID;

/** 계정 번호. 다른 종류의 번호와 바꿔 넣는 실수를 컴파일 단계에서 막는다. */
public record AccountId(UUID value) {

    public AccountId {
        Objects.requireNonNull(value, "value");
    }
}
