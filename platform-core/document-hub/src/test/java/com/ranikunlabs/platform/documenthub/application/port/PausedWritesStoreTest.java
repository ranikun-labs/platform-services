package com.ranikunlabs.platform.documenthub.application.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * 쓰기 중단 감싸개(계약 §12.1). 허용 목록은 조회(find로 시작하는 메서드)뿐이다.
 * 그 밖의 메서드는 새로 생겨도 기본으로 거부되어야 하며, 저장소에 닿으면 이 시험이 실패한다.
 */
class PausedWritesStoreTest {

    /** 중단과 무관하게 항상 통과하는 메서드. 지금은 없다. 추가하려면 계약 근거와 함께 여기에 적는다. */
    private static final List<String> ALWAYS_ALLOWED = List.of();

    @Test
    void everyNonReadMethodOfThePortIsRefusedBeforeTheInnerStoreIsTouched() {
        for (Method method : DocumentHubStore.class.getMethods()) {
            String name = method.getName();
            if (name.startsWith("find") || ALWAYS_ALLOWED.contains(name)) {
                continue;
            }
            var calls = new ArrayList<String>();
            var paused = new PausedWritesStore(recording(calls));
            Object[] args = argumentsOf(method);
            assertThatThrownBy(() -> invoke(paused, method, args))
                    .as("method %s must be refused while paused", name)
                    .isInstanceOfSatisfying(DocumentHubException.class,
                            refused -> assertThat(refused.code()).isEqualTo(DocumentHubErrorCode.WRITES_PAUSED));
            assertThat(calls).as("method %s must not reach the inner store", name).isEmpty();
        }
    }

    @Test
    void everyFindMethodOfThePortPassesThroughToTheInnerStore() {
        for (Method method : DocumentHubStore.class.getMethods()) {
            String name = method.getName();
            if (!name.startsWith("find")) {
                continue;
            }
            var calls = new ArrayList<String>();
            var paused = new PausedWritesStore(recording(calls));
            Object[] args = argumentsOf(method);
            try {
                invoke(paused, method, args);
            } catch (Throwable unexpected) {
                throw new AssertionError("method " + name + " should delegate", unexpected);
            }
            assertThat(calls).as("method %s must delegate once", name).containsExactly(name);
        }
    }

    /** 포트에 메서드가 몇 개인지까지 고정한다. 새 메서드는 이 시험과 위 시험을 함께 통과해야 한다. */
    @Test
    void thePortSurfaceIsWhatThisTestKnows() {
        List<String> names = java.util.Arrays.stream(DocumentHubStore.class.getMethods())
                .map(Method::getName).sorted().toList();
        assertThat(names).containsExactly("createCategory", "createDefaultCategory", "createDocument",
                "deleteCategory", "deleteDocument", "findCategories", "findDocument", "findDocuments", "findUsage",
                "renameCategory", "replayDocument", "requireWritesOpen", "updateDocument");
    }

    private static Object[] argumentsOf(Method method) {
        Object[] args = new Object[method.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            Class<?> type = method.getParameterTypes()[i];
            args[i] = type == int.class ? 0 : type == boolean.class ? false : null;
        }
        return args;
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    /** 호출된 메서드 이름만 기록하는 대역. 결과는 빈 값으로 답한다. */
    private static DocumentHubStore recording(List<String> calls) {
        return (DocumentHubStore) Proxy.newProxyInstance(DocumentHubStore.class.getClassLoader(),
                new Class<?>[]{DocumentHubStore.class}, (proxy, method, args) -> {
                    calls.add(method.getName());
                    if (method.getReturnType() == List.class) {
                        return List.of();
                    }
                    if (method.getReturnType() == Optional.class) {
                        return Optional.empty();
                    }
                    return null;
                });
    }
}
