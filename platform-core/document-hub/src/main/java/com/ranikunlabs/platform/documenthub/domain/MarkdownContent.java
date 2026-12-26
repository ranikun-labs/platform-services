package com.ranikunlabs.platform.documenthub.domain;

/** Markdown 원문. 받은 그대로 보관한다. 빈 문서도 허용한다. */
public record MarkdownContent(String value, long utf8Bytes) {

    public static MarkdownContent of(String raw, DocumentHubLimits limits) {
        if (raw == null) {
            throw DocumentHubException.invalid("content");
        }
        long bytes = ByteCounter.utf8Bytes(raw, "content");
        if (bytes > limits.maxContentBytes()) {
            throw new DocumentHubException(DocumentHubErrorCode.DOCUMENT_TOO_LARGE);
        }
        return new MarkdownContent(raw, bytes);
    }

    /** 본문이 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "MarkdownContent[utf8Bytes=" + utf8Bytes + "]";
    }
}
