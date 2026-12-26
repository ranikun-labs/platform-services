package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 쓰기가 몰리면 일부를 일시 거부하는 저장소도 계약 시험을 통과하는지 확인한다. 거부한 쓰기의 절반쯤은 이미 반영돼 있다.
 * 하나씩 보내는 요청은 거부하지 않는다.
 */
class ContentionRejectingStoreTest extends DocumentHubStoreContractTest {

    private final InMemoryDocumentHubStore memory = new InMemoryDocumentHubStore();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger contended = new AtomicInteger();
    private final DocumentHubStore store = (DocumentHubStore) Proxy.newProxyInstance(
            DocumentHubStore.class.getClassLoader(), new Class<?>[] {DocumentHubStore.class},
            (proxy, method, arguments) -> method.getName().startsWith("find")
                    ? call(method, arguments) : write(method, arguments));

    private Object write(Method method, Object[] arguments) throws Throwable {
        inFlight.incrementAndGet();
        try {
            LockSupport.parkNanos(50_000);
            int turn = inFlight.get() > 1 ? contended.incrementAndGet() % 4 : 0;
            if (turn == 1) {
                throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
            }
            Object result = call(method, arguments);
            if (turn == 2) {
                throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
            }
            return result;
        } finally {
            inFlight.decrementAndGet();
        }
    }

    private Object call(Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(memory, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Override
    protected DocumentHubStore store() {
        return store;
    }

    @Override
    protected void close(AccountId accountId) {
        memory.close(accountId);
    }

    @Override
    protected boolean mayRejectUnderContention() {
        return true;
    }

    /** 거부가 실제로 일어나지 않으면 이 시험은 아무것도 확인하지 못한다. */
    @Override
    @Test
    void concurrentCreatesNeverExceedStorage() throws Exception {
        super.concurrentCreatesNeverExceedStorage();
        assertThat(contended.get()).isGreaterThan(4);
    }
}
