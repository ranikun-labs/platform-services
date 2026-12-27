package com.ranikunlabs.platform.documenthub.domain;

import java.util.Objects;
import java.util.Optional;

/** 예외 메시지에는 오류 코드와 항목 이름만 넣는다. 사용자가 입력한 값은 넣지 않는다. */
public final class DocumentHubException extends RuntimeException {

    private final DocumentHubErrorCode code;
    private final String field;

    public DocumentHubException(DocumentHubErrorCode code) {
        this(code, null);
    }

    private DocumentHubException(DocumentHubErrorCode code, String field) {
        super(field == null ? code.name() : code.name() + ": " + field);
        this.code = Objects.requireNonNull(code, "code");
        this.field = field;
    }

    public static DocumentHubException invalid(String field) {
        return new DocumentHubException(DocumentHubErrorCode.INVALID_REQUEST, field);
    }

    public DocumentHubErrorCode code() {
        return code;
    }

    /** {@code INVALID_REQUEST}일 때 문제가 된 항목 이름. */
    public Optional<String> field() {
        return Optional.ofNullable(field);
    }
}
