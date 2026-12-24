package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Document;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.MarkdownContent;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * @param contentFingerprintExpiresAt 있으면 키가 달라도 이 시각 전의 같은 내용 생성을 중복으로 본다(MCP 전용).
 *                                    내용 비교에는 {@code duplicateGuard.fingerprint}를 쓴다. 앞선 문서가 만든 그대로(버전 1)일 때만
 *                                    중복이고, 그 뒤 바뀌었거나 지워졌으면 새로 만든다.
 */
public record CreateDocumentCommand(AccountId accountId, Document document, MarkdownContent content,
                                    DuplicateGuard duplicateGuard, Optional<Instant> contentFingerprintExpiresAt,
                                    DocumentHubLimits limits) {

    public CreateDocumentCommand {
        Objects.requireNonNull(accountId, "accountId");
    }
}
