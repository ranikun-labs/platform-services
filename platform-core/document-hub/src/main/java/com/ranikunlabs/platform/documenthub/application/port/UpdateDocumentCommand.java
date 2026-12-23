package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentChange;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;
import com.ranikunlabs.platform.documenthub.domain.DocumentId;

import java.time.Instant;
import java.util.Objects;

public record UpdateDocumentCommand(AccountId accountId, DocumentId documentId, int expectedVersion,
                                    DocumentChange change, DocumentHubLimits limits, Instant now) {

    public UpdateDocumentCommand {
        Objects.requireNonNull(accountId, "accountId");
    }
}
