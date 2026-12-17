package com.ranikunlabs.platform.identity.core;

import java.util.Optional;

/**
 * 신규 Dev AI 로그인 ID 정규화(계약 부록 J.5, DEC-162·DEC-166). 서버가 입력 경계에서 1회 한다.
 *
 * <p>허용 문자 {@code [a-z0-9._-]}, 4~32자, 첫·끝 글자는 영숫자, 구분자({@code . _ -})가 연속되면 거부한다.
 * ASCII 대문자는 소문자로 바꾼다(변환할지 거부할지는 Owner 확인 대상이라 J.5 제안대로 변환한다).
 * 비 ASCII 문자는 변환하지 않고 거부한다. 앞뒤 공백도 거부한다(trim하지 않는다).
 */
public final class DevAiLoginId {

    public static final int MIN_LENGTH = 4;
    public static final int MAX_LENGTH = 32;

    private DevAiLoginId() {
    }

    /** 정규화된 값을 돌려준다. 규칙을 어기면 비어 있다. */
    public static Optional<String> normalize(String input) {
        if (input == null || input.length() < MIN_LENGTH || input.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        StringBuilder out = new StringBuilder(input.length());
        boolean previousSeparator = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            boolean separator = c == '.' || c == '_' || c == '-';
            if (!alnum && !separator) {
                return Optional.empty();
            }
            if (separator && (i == 0 || i == input.length() - 1 || previousSeparator)) {
                return Optional.empty();
            }
            previousSeparator = separator;
            out.append(c);
        }
        return Optional.of(out.toString());
    }
}
