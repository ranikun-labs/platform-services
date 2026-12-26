package com.ranikunlabs.platform.documenthub.domain;

import java.util.Objects;
import java.util.UUID;

/** 카테고리 번호. 다른 종류의 번호와 바꿔 넣는 실수를 컴파일 단계에서 막는다. */
public record CategoryId(UUID value) {

    public CategoryId {
        Objects.requireNonNull(value, "value");
    }
}
