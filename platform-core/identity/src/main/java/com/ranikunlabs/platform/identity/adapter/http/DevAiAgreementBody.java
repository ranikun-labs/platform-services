package com.ranikunlabs.platform.identity.adapter.http;

import java.util.Map;
import java.util.Set;

/**
 * 가입 확인 필드(부록 O.4). 이메일 가입과 Google 확인 요청이 같은 규칙을 쓴다. 불리언 true만 확인으로 본다.
 * 값이 없는 것은 "확인하지 않음"이고, 불리언이 아닌 값은 형식 위반이다.
 */
record DevAiAgreementBody(boolean ageConfirmed, boolean termsAgreed, String termsVersion) {

    static final Set<String> FIELDS = Set.of("ageConfirmed", "termsAgreed", "termsVersion");

    static DevAiAgreementBody from(Map<String, Object> body) {
        Object version = body.get("termsVersion");
        if (body.containsKey("termsVersion") && !(version instanceof String)) {
            throw new DevAiAuthController.InvalidBodyException();
        }
        return new DevAiAgreementBody(flag(body, "ageConfirmed"), flag(body, "termsAgreed"), (String) version);
    }

    private static boolean flag(Map<String, Object> body, String name) {
        if (!body.containsKey(name)) {
            return false;
        }
        if (body.get(name) instanceof Boolean value) {
            return value;
        }
        throw new DevAiAuthController.InvalidBodyException();
    }
}
