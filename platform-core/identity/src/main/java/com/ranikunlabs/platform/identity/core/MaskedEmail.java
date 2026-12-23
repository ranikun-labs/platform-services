package com.ranikunlabs.platform.identity.core;

/** 화면 표시용으로 첫 글자와 도메인만 남긴 이메일. 전체 주소는 응답에 싣지 않는다. */
public final class MaskedEmail {

    private MaskedEmail() {
    }

    /** 이메일 형식이 아니면 빈 문자열이다. */
    public static String of(String email) {
        int at = email.lastIndexOf('@');
        return at < 1 ? "" : email.substring(0, email.offsetByCodePoints(0, 1)) + "***" + email.substring(at);
    }
}
