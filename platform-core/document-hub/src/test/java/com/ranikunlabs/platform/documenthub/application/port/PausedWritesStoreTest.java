package com.ranikunlabs.platform.documenthub.application.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 쓰기 중단 감싸개(계약 §12.1). 쓰기는 원래 저장소에 닿기 전에 {@code WRITES_PAUSED}로 거부하고, 읽기만 넘긴다.
 * 시험 대역은 호출을 세기만 하므로 DynamoDB 쓰기 0회를 직접 확인한다.
 */
class PausedWritesStoreTest {

    /** 포트에 쓰기 메서드가 새로 생기면 이 목록이 자라지 않아도 아래 시험이 빠짐을 잡는다. */
    private static final List<String> WRITE_PREFIXES = List.of("create", "rename", "delete", "update", "replay");

    @ParameterizedTest
    @ValueSource(strings = {"createCategory", "renameCategory", "deleteCategory", "createDocument", "updateDocument",
            "deleteDocument", "replayDocument", "createDefaultCategory"})
    void everyWriteIsRefusedBeforeTheInnerStoreIsTouched(String name) {
        var calls = new ArrayList<String>();
        var paused = new PausedWritesStore(recording(calls));

        Method method = writeMethod(name);
        Object[] args = new Object[method.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            // 기본형 인자는 0으로 채운다. 감싸개는 인자를 읽지 않아야 한다.
            Class<?> type = method.getParameterTypes()[i];
            args[i] = type == int.class ? 0 : type == boolean.class ? false : null;
        }
        assertThatThrownBy(() -> invoke(paused, method, args))
                .isInstanceOfSatisfying(DocumentHubException.class,
                        refused -> assertThat(refused.code()).isEqualTo(DocumentHubErrorCode.WRITES_PAUSED));
        assertThat(calls).isEmpty();
    }

    @Test
    void readsPassThroughToTheInnerStore() {
        var calls = new ArrayList<String>();
        var paused = new PausedWritesStore(recording(calls));

        paused.findCategories(null);
        paused.findDocuments(null);
        paused.findDocument(null, null);
        paused.findUsage(null);

        assertThat(calls).containsExactly("findCategories", "findDocuments", "findDocument", "findUsage");
    }

    /** 포트의 쓰기 메서드가 모두 감싸개에서 막히는지. 새 쓰기가 추가되면 여기서 실패한다. */
    @Test
    void everyWriteMethodOfThePortIsCoveredByTheWrapper() {
        var covered = List.of("createCategory", "renameCategory", "deleteCategory", "createDocument",
                "updateDocument", "deleteDocument", "replayDocument", "createDefaultCategory");
        List<String> ports = java.util.Arrays.stream(DocumentHubStore.class.getMethods())
                .map(Method::getName)
                .filter(name -> WRITE_PREFIXES.stream().anyMatch(name::startsWith))
                .sorted()
                .toList();
        assertThat(ports).containsExactlyInAnyOrderElementsOf(covered);
    }

    private static Method writeMethod(String name) {
        return java.util.Arrays.stream(DocumentHubStore.class.getMethods())
                .filter(method -> method.getName().equals(name)).findFirst().orElseThrow();
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    /** 호출된 메서드 이름만 기록하는 대역. 결과는 빈 값으로 답한다. */
    private static DocumentHubStore recording(List<String> calls) {
        return (DocumentHubStore) Proxy.newProxyInstance(DocumentHubStore.class.getClassLoader(),
                new Class<?>[]{DocumentHubStore.class}, (proxy, method, args) -> {
                    calls.add(method.getName());
                    if (method.getReturnType() == java.util.List.class) {
                        return List.of();
                    }
                    if (method.getReturnType() == Optional.class) {
                        return Optional.empty();
                    }
                    return null;
                });
    }
}
