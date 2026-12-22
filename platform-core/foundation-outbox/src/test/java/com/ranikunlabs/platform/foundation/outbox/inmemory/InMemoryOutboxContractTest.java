package com.ranikunlabs.platform.foundation.outbox.inmemory;

import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.InMemoryOutboxAdapter;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.testkit.OutboxContractSuite;

import java.util.List;

/** 인메모리 기준 어댑터가 TCK를 통과하는지 확인한다. */
class InMemoryOutboxContractTest extends OutboxContractSuite {

    @Override
    protected Subject newSubject(OutboxPolicy policy) {
        InMemoryOutboxAdapter adapter = new InMemoryOutboxAdapter(policy);
        return new Subject() {
            @Override
            public OutboxRelayPort relay() {
                return adapter;
            }

            @Override
            public void appendInTransaction(List<OutboxEvent> events) {
                InMemoryOutboxAdapter.Transaction tx = adapter.newTransaction();
                events.forEach(e -> adapter.stage(tx, e));
                adapter.commit(tx);
            }

            @Override
            public AppendOutcome appendIdempotent(OutboxEvent event) {
                return adapter.appendIdempotent(event);
            }
        };
    }
}
