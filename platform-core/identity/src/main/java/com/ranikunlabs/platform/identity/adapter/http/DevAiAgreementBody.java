package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.TermsCatalog;

import java.util.Map;
import java.util.Set;

/**
 * 가입 확인 필드(부록 O.4). 이메일 가입과 Google 확인 요청이 같은 규칙을 쓴다. 불리언 true만 확인으로 본다.
 * 값이 없는 것은 "확인하지 않음"이고, 불리언이 아닌 값은 형식 위반이다.
 *
 * <p>{@code privacyNoticeVersion}은 화면이 보여 준 개인정보 고지의 버전이다(RPL-673). 필드가 없으면
 * {@link TermsCatalog#LEGACY_SHOWN_NOTICE_VERSION}으로 본다. 문자열이 아니거나 null이면 형식 위반이다.
 * 재동의 경로는 이 값을 판정에 쓰지 않는다.
 */
record DevAiAgreementBody(boolean ageConfirmed, boolean termsAgreed, String termsVersion, String privacyNoticeVersion) {

    static final Set<String> FIELDS = Set.of("ageConfirmed", "termsAgreed", "termsVersion", "privacyNoticeVersion");

    static DevAiAgreementBody from(Map<String, Object> body) {
        Object version = body.get("termsVersion");
        if (body.containsKey("termsVersion") && !(version instanceof String)) {
            throw new DevAiAuthController.InvalidBodyException();
        }
        Object notice = body.get("privacyNoticeVersion");
        String noticeVersion;
        if (body.containsKey("privacyNoticeVersion")) {
            if (!(notice instanceof String text)) {
                throw new DevAiAuthController.InvalidBodyException();
            }
            noticeVersion = text;
        } else {
            noticeVersion = TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION;
        }
        return new DevAiAgreementBody(flag(body, "ageConfirmed"), flag(body, "termsAgreed"), (String) version, noticeVersion);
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
