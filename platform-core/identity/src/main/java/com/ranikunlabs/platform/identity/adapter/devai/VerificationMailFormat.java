package com.ranikunlabs.platform.identity.adapter.devai;

import java.util.function.Supplier;

/**
 * Dev AI 메일의 모양. 설정 {@code verification-mail} 하나로 고르고, 비었거나 모르는 값이면 {@link #TEXT}다.
 * 그림은 가입 인증 메일에만 있다. {@link #HTML_IMAGE}에서도 나머지 메일은 그림 없는 HTML이다.
 */
public enum VerificationMailFormat {

    /** 글자만 있는 메일(기본). */
    TEXT("text", () -> null),
    /** 그림 없는 한국어 HTML과 같은 내용의 글자 본문. */
    HTML("html", () -> DevAiMailTemplate.load("verify-code-ko-noart.html", "verify-code-ko.txt")),
    /** 그림 있는 한국어 HTML과 같은 내용의 글자 본문. */
    HTML_IMAGE("html-image", () -> DevAiMailTemplate.load(
            "verify-code-ko.html", "verify-code-ko.txt", "devai-verify.png", "devai-verify"));

    private final String setting;
    private final Supplier<DevAiMailTemplate> template;

    VerificationMailFormat(String setting, Supplier<DevAiMailTemplate> template) {
        this.setting = setting;
        this.template = template;
    }

    public static VerificationMailFormat of(String value) {
        for (VerificationMailFormat format : values()) {
            if (value != null && format.setting.equalsIgnoreCase(value.trim())) {
                return format;
            }
        }
        return TEXT;
    }

    /** 서식을 읽는다. {@link #TEXT}는 서식이 없어 null이다. */
    DevAiMailTemplate load() {
        return template.get();
    }
}
