package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;

class InMemoryDocumentHubStoreTest extends DocumentHubStoreContractTest {

    private final InMemoryDocumentHubStore store = new InMemoryDocumentHubStore();

    @Override
    protected DocumentHubStore store() {
        return store;
    }

    @Override
    protected void close(AccountId accountId) {
        store.close(accountId);
    }
}
