package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Objects;
import java.util.UUID;

/** 제시된 refresh 토큰이 속한 family의 참조. 로그아웃이 현재 family만 폐기할 때 쓴다. */
public record FamilyRef(UUID accountId, String familyId) {

    public FamilyRef {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(familyId);
    }
}
